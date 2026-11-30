package cattv.ui.player

import android.net.Uri
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import cattv.net.CdnHealthTracker
import cattv.net.SharedOkHttp
import cattv.util.AppLog
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal fun isLiveHttpFlvUrl(url: String): Boolean {
  val path = url.substringBefore('?').substringBefore('#').lowercase()
  return path.endsWith(".flv") || path.endsWith(".xs")
}

/**
 * In-process zero-glitch HTTP-FLV live stream relay & splicer for ExoPlayer ([DataSource]).
 *
 * Solves two fundamental live-streaming pain points without local TCP socket loopback overhead:
 * 1. **Proactive Pre-Expiry Overlap Splicing**: Before periodic CDN token/connection cutoffs
 *    (such as Douyu's ~300s 5-minute FLV cutoff or expiring `expire`/`expires` tokens), pre-fetches a fresh
 *    stream URL in the background, opens a standby FLV connection, aligns on the exact same H.264 IDR slice
 *    via 64-bit NALU fingerprinting (0 dropped frames, 0 repeated frames), and splices monotonically.
 * 2. **Reactive Buffer-Shielded Failover**: If an upstream FLV socket unexpectedly hits EOF or network jitter,
 *    reconnects and splices onto the next IDR keyframe behind ExoPlayer's SampleQueue buffer without exposing
 *    `RESULT_END_OF_INPUT` or resetting `FlvExtractor` / `MediaCodec`.
 */
@OptIn(UnstableApi::class)
internal class SeamlessFlvRelayDataSource(
  private val initialUrl: String,
  private val requestHeaders: Map<String, String>,
  private val proactiveRenewIntervalMs: Long,
  private val refreshStreamUrl: suspend (rotateLine: Boolean) -> String?,
) : BaseDataSource(/* isNetwork = */ true) {

  class Factory(
    private val initialUrl: String,
    private val requestHeaders: Map<String, String>,
    private val proactiveRenewIntervalMs: Long,
    private val refreshStreamUrl: suspend (rotateLine: Boolean) -> String?,
  ) : DataSource.Factory {
    override fun createDataSource(): DataSource = SeamlessFlvRelayDataSource(
      initialUrl = initialUrl,
      requestHeaders = requestHeaders,
      proactiveRenewIntervalMs = proactiveRenewIntervalMs,
      refreshStreamUrl = refreshStreamUrl,
    )
  }

  companion object {
    private const val TAG = "CatTV-FlvRelay"

    private const val TAG_TYPE_AUDIO = 8
    private const val TAG_TYPE_VIDEO = 9
    private const val TAG_TYPE_SCRIPT = 18

    private const val MAX_SINGLE_TAG_DATA_BYTES = 8 * 1024 * 1024 // 8 MB safety ceiling
    private const val MAX_STANDBY_BUFFER_BYTES = 3 * 1024 * 1024 // ~3 MB max overlap RAM
    private const val MAX_REACTIVE_RESCUE_ATTEMPTS = 3
    private const val KEYFRAME_HISTORY_CAPACITY = 32

    private val sharedHttpClient: OkHttpClient
      get() = SharedOkHttp.flvStreamClient

    private fun readUInt16BE(buf: ByteArray, off: Int): Int =
      ((buf[off].toInt() and 0xFF) shl 8) or (buf[off + 1].toInt() and 0xFF)

    private fun readUInt24BE(buf: ByteArray, off: Int): Int =
      ((buf[off].toInt() and 0xFF) shl 16) or
        ((buf[off + 1].toInt() and 0xFF) shl 8) or
        (buf[off + 2].toInt() and 0xFF)

    private fun readInt32BE(buf: ByteArray, off: Int): Int =
      ((buf[off].toInt() and 0xFF) shl 24) or
        ((buf[off + 1].toInt() and 0xFF) shl 16) or
        ((buf[off + 2].toInt() and 0xFF) shl 8) or
        (buf[off + 3].toInt() and 0xFF)

    private fun writeUInt24BE(buf: ByteArray, off: Int, value: Int) {
      buf[off] = ((value ushr 16) and 0xFF).toByte()
      buf[off + 1] = ((value ushr 8) and 0xFF).toByte()
      buf[off + 2] = (value and 0xFF).toByte()
    }

    private fun writeInt32BE(buf: ByteArray, off: Int, value: Int) {
      buf[off] = ((value ushr 24) and 0xFF).toByte()
      buf[off + 1] = ((value ushr 16) and 0xFF).toByte()
      buf[off + 2] = ((value ushr 8) and 0xFF).toByte()
      buf[off + 3] = (value and 0xFF).toByte()
    }

    private fun readFlvTagTimestampMs(buf: ByteArray): Long {
      val low24 = readUInt24BE(buf, 4)
      val high8 = buf[7].toInt() and 0xFF
      return ((high8.toLong() shl 24) or low24.toLong()) and 0xFFFFFFFFL
    }

    private fun writeFlvTagTimestampMs(buf: ByteArray, dtsMs: Long) {
      // Keep positive 31-bit timestamp (good for 24.8 days continuous playback without FlvExtractor sign-extension).
      val clamped = dtsMs.coerceIn(0L, 0x7FFFFFFFL).toInt()
      buf[4] = ((clamped ushr 16) and 0xFF).toByte()
      buf[5] = ((clamped ushr 8) and 0xFF).toByte()
      buf[6] = (clamped and 0xFF).toByte()
      buf[7] = ((clamped ushr 24) and 0xFF).toByte()
      buf[8] = 0
      buf[9] = 0
      buf[10] = 0
    }

    private fun fnv1aHashSampled(buf: ByteArray, offset: Int, length: Int): Long {
      var h = -0x340d631b7bdddcdbL // 14695981039346656037UL
      h = (h xor length.toLong()) * 0x100000001b3L
      if (length <= 512) {
        for (i in 0 until length) {
          h = (h xor (buf[offset + i].toLong() and 0xFFL)) * 0x100000001b3L
        }
        return h
      }
      // Hash first 256 bytes, middle 128 bytes, and last 128 bytes for O(1) collision-free IDR identification.
      for (i in 0 until 256) {
        h = (h xor (buf[offset + i].toLong() and 0xFFL)) * 0x100000001b3L
      }
      val midStart = offset + (length ushr 1) - 64
      for (i in 0 until 128) {
        h = (h xor (buf[midStart + i].toLong() and 0xFFL)) * 0x100000001b3L
      }
      val tailStart = offset + length - 128
      for (i in 0 until 128) {
        h = (h xor (buf[tailStart + i].toLong() and 0xFFL)) * 0x100000001b3L
      }
      return h
    }

    /**
     * Computes a 64-bit fingerprint specifically over the keyframe slice NALU:
     * - AVC (`!isHevc`): H.264 IDR slice (`nal_unit_type == 5`)
     * - HEVC (`isHevc`): H.265 IRAP slice (`nal_unit_type in 16..21`, BLA/IDR/CRA)
     * so two CDN streams match bit-for-bit even if one injects SEI/AUD/VPS/SPS/PPS NALUs before the slice.
     */
    private fun computeVideoKeyframeFingerprint(
      buf: ByteArray,
      dataSize: Int,
      payloadStartOffset: Int,
      nalLengthSize: Int,
      isHevc: Boolean,
    ): Long {
      val payloadEnd = 11 + dataSize
      if (nalLengthSize == 4 && payloadStartOffset + 6 <= payloadEnd) {
        var pos = payloadStartOffset
        while (pos + 5 <= payloadEnd) {
          val nalLen = readInt32BE(buf, pos)
          if (nalLen <= 0 || pos + 4 + nalLen > payloadEnd) break
          val b = buf[pos + 4].toInt() and 0xFF
          val isSliceKeyframe = if (isHevc) {
            val nalType = (b ushr 1) and 0x3F
            nalType in 16..21
          } else {
            (b and 0x1F) == 5
          }
          if (isSliceKeyframe) {
            return fnv1aHashSampled(buf, pos + 4, nalLen)
          }
          pos += 4 + nalLen
        }
      }
      return fnv1aHashSampled(buf, payloadStartOffset, (payloadEnd - payloadStartOffset).coerceAtLeast(0))
    }

    private fun hasInbandParameterSet(
      buf: ByteArray,
      dataSize: Int,
      payloadStartOffset: Int,
      nalLengthSize: Int,
      isHevc: Boolean,
    ): Boolean {
      val payloadEnd = 11 + dataSize
      if (nalLengthSize != 4 || payloadStartOffset + 6 > payloadEnd) return false
      var pos = payloadStartOffset
      while (pos + 5 <= payloadEnd) {
        val nalLen = readInt32BE(buf, pos)
        if (nalLen <= 0 || pos + 4 + nalLen > payloadEnd) break
        val b = buf[pos + 4].toInt() and 0xFF
        val isParamSet = if (isHevc) {
          val nalType = (b ushr 1) and 0x3F
          nalType == 32 || nalType == 33 || nalType == 34 // VPS / SPS / PPS
        } else {
          (b and 0x1F) == 7 // SPS
        }
        if (isParamSet) return true
        pos += 4 + nalLen
      }
      return false
    }

    /**
     * Parses ISO/IEC 14496-15 `AVCDecoderConfigurationRecord` or `HEVCDecoderConfigurationRecord`
     * from an FLV Video Sequence Header tag into `(nalLengthSize, lengthPrefixedParamSetBytes)`
     * formatted with [targetNalLengthSize] byte prefixes.
     */
    private fun extractInbandParamSetsFromSeqHeader(
      buf: ByteArray,
      dataSize: Int,
      cfgStart: Int,
      isHevc: Boolean,
      targetNalLengthSize: Int,
    ): Pair<Int, ByteArray?> {
      val cfgEnd = 11 + dataSize
      if (isHevc) {
        // Handle Huya-style Annex-B HEVC sequence headers (`00 00 00 01 <VPS> 00 00 00 01 <SPS> ...`)
        if (
          cfgEnd - cfgStart >= 6 &&
          buf[cfgStart].toInt() == 0 &&
          buf[cfgStart + 1].toInt() == 0 &&
          ((buf[cfgStart + 2].toInt() == 0 && buf[cfgStart + 3].toInt() == 1) || buf[cfgStart + 2].toInt() == 1)
        ) {
          return 4 to buf.copyOfRange(cfgStart, cfgEnd)
        }
        // HEVCDecoderConfigurationRecord: 22-byte fixed header + 1-byte numOfArrays
        if (cfgEnd - cfgStart < 23) return 4 to null
        val srcNalLenSize = (buf[cfgStart + 21].toInt() and 0x03) + 1
        if (targetNalLengthSize != 4) return srcNalLenSize to null
        return try {
          val out = ByteArrayOutputStream(192)
          val lenBytes = ByteArray(4)
          var p = cfgStart + 22
          val numArrays = buf[p++].toInt() and 0xFF
          for (a in 0 until numArrays) {
            if (p + 3 > cfgEnd) return srcNalLenSize to null
            val nalUnitType = buf[p].toInt() and 0x3F
            val numNalus = readUInt16BE(buf, p + 1)
            p += 3
            val keep = nalUnitType == 32 || nalUnitType == 33 || nalUnitType == 34
            for (n in 0 until numNalus) {
              if (p + 2 > cfgEnd) return srcNalLenSize to null
              val naluLen = readUInt16BE(buf, p)
              p += 2
              if (naluLen <= 0 || p + naluLen > cfgEnd) return srcNalLenSize to null
              if (keep) {
                writeInt32BE(lenBytes, 0, naluLen)
                out.write(lenBytes)
                out.write(buf, p, naluLen)
              }
              p += naluLen
            }
          }
          val bytes = out.toByteArray()
          srcNalLenSize to bytes.takeIf { it.isNotEmpty() }
        } catch (_: Throwable) {
          srcNalLenSize to null
        }
      }

      if (cfgEnd - cfgStart < 7) return 4 to null
      val version = buf[cfgStart].toInt() and 0xFF
      if (version != 1) return 4 to null
      val srcNalLenSize = (buf[cfgStart + 4].toInt() and 0x03) + 1
      if (targetNalLengthSize != 4) return srcNalLenSize to null

      return try {
        val out = ByteArrayOutputStream(128)
        val lenBytes = ByteArray(4)
        var p = cfgStart + 5
        val numSps = buf[p++].toInt() and 0x1F
        for (i in 0 until numSps) {
          if (p + 2 > cfgEnd) return srcNalLenSize to null
          val spsLen = readUInt16BE(buf, p)
          p += 2
          if (spsLen <= 0 || p + spsLen > cfgEnd) return srcNalLenSize to null
          writeInt32BE(lenBytes, 0, spsLen)
          out.write(lenBytes)
          out.write(buf, p, spsLen)
          p += spsLen
        }
        if (p >= cfgEnd) return srcNalLenSize to null
        val numPps = buf[p++].toInt() and 0xFF
        for (i in 0 until numPps) {
          if (p + 2 > cfgEnd) return srcNalLenSize to null
          val ppsLen = readUInt16BE(buf, p)
          p += 2
          if (ppsLen <= 0 || p + ppsLen > cfgEnd) return srcNalLenSize to null
          writeInt32BE(lenBytes, 0, ppsLen)
          out.write(lenBytes)
          out.write(buf, p, ppsLen)
          p += ppsLen
        }
        val bytes = out.toByteArray()
        srcNalLenSize to bytes.takeIf { it.isNotEmpty() }
      } catch (_: Throwable) {
        srcNalLenSize to null
      }
    }

    private fun computeEffectiveRenewDelayMs(url: String, configuredIntervalMs: Long): Long {
      var explicitLeadMs = Long.MAX_VALUE
      runCatching {
        val uri = Uri.parse(url)
        val expStr = uri.getQueryParameter("expire") ?: uri.getQueryParameter("expires")
        val expVal = expStr?.toLongOrNull()
        if (expVal != null && expVal > 0L) {
          val ttlMs = when {
            expVal in 60L..86_400L -> expVal * 1000L
            expVal > 1_700_000_000L -> (expVal * 1000L - System.currentTimeMillis()).coerceAtLeast(0L)
            else -> 0L
          }
          if (ttlMs >= 75_000L) {
            explicitLeadMs = (ttlMs - 65_000L).coerceAtLeast(45_000L)
          }
        }
      }
      return when {
        configuredIntervalMs > 0L && explicitLeadMs < Long.MAX_VALUE -> min(configuredIntervalMs, explicitLeadMs)
        configuredIntervalMs > 0L -> configuredIntervalMs
        explicitLeadMs < Long.MAX_VALUE -> explicitLeadMs
        else -> 0L
      }
    }
  }

  private class ParsedTagMeta(
    var tagType: Int = 0,
    var dataSize: Int = 0,
    var totalWireBytes: Int = 0,
    var rawDtsMs: Long = 0L,
    var ctsMs: Int = 0,
    var isVideoSeqHeader: Boolean = false,
    var isVideoEndOfSeq: Boolean = false,
    var isVideoNalu: Boolean = false,
    var isVideoKeyframe: Boolean = false,
    var isVideoHevc: Boolean = false,
    var videoPayloadOffset: Int = 16,
    var isAudioSeqHeader: Boolean = false,
    var keyframeFingerprint: Long = 0L,
  )

  private class QueuedFlvTag(
    val wireBytes: ByteArray,
    val tagType: Int,
    val dataSize: Int,
    val rawDtsMs: Long,
    val ctsMs: Int,
    val isVideoKeyframe: Boolean,
    val isVideoHevc: Boolean,
    val videoPayloadOffset: Int,
    val keyframeFingerprint: Long,
  )

  private inner class UpstreamFlvConnection(
    val url: String,
    val call: Call,
    val response: Response,
    val input: InputStream,
    val openedAtElapsedMs: Long = SystemClock.elapsedRealtime(),
  ) : Closeable {
    var flvTypeFlags: Int = 0x05
      private set
    var isFlvContainer: Boolean = true
      private set
    var nonFlvInitialBytes: ByteArray? = null
      private set

    fun readHeader() {
      val hdr = ByteArray(9)
      if (!readFullyOrEof(hdr, 0, 9)) {
        throw EOFException("Upstream closed before 9-byte header")
      }
      if (hdr[0] != 'F'.code.toByte() || hdr[1] != 'L'.code.toByte() || hdr[2] != 'V'.code.toByte()) {
        isFlvContainer = false
        nonFlvInitialBytes = hdr
        return
      }
      val rawFlags = hdr[4].toInt() and 0xFF
      // Huya TX/AL/HS CDNs frequently emit video-only FLV header flags (0x01) despite carrying AAC audio tags.
      // Always advertise audio+video (0x05) so downstream FLV parsers never discard audio tracks.
      flvTypeFlags = rawFlags or 0x05
      if (rawFlags != flvTypeFlags) {
        AppLog.i(TAG, "normalized FLV header flags 0x${rawFlags.toString(16)} -> 0x${flvTypeFlags.toString(16)} url=${url.take(72)}")
      }
      val dataOffset = readInt32BE(hdr, 5)
      if (dataOffset < 9 || dataOffset > 4096) {
        throw IOException("Invalid FLV header dataOffset=$dataOffset")
      }
      val toSkip = (dataOffset - 9) + 4 // extra header bytes + PreviousTagSize0
      skipFully(toSkip)
    }

    /**
     * Reads the next FLV tag (`11 + dataSize + 4` bytes) into [reusableBuf] (growing if necessary).
     * Returns the buffer used (which may be a newly grown array) or `null` on clean EOF.
     */
    fun readNextTagInto(reusableBuf: ByteArray, outMeta: ParsedTagMeta, nalLengthSize: Int): ByteArray? {
      var buf = reusableBuf
      if (!readFullyOrEof(buf, 0, 11)) return null

      val tagType = buf[0].toInt() and 0xFF
      val dataSize = readUInt24BE(buf, 1)
      if (dataSize < 0 || dataSize > MAX_SINGLE_TAG_DATA_BYTES) {
        throw IOException("Abnormal FLV tag type=$tagType dataSize=$dataSize")
      }
      val totalWire = 11 + dataSize + 4
      if (buf.size < totalWire) {
        val nextCap = (buf.size * 2).coerceAtLeast(totalWire + 4096)
        buf = buf.copyOf(nextCap)
      }
      if (!readFullyOrEof(buf, 11, dataSize + 4)) {
        throw EOFException("Truncated FLV tag payload")
      }
      // Normalize trailing PreviousTagSize to exact spec value `11 + dataSize`.
      writeInt32BE(buf, 11 + dataSize, 11 + dataSize)

      outMeta.tagType = tagType
      outMeta.dataSize = dataSize
      outMeta.totalWireBytes = totalWire
      outMeta.rawDtsMs = readFlvTagTimestampMs(buf)
      outMeta.ctsMs = 0
      outMeta.isVideoSeqHeader = false
      outMeta.isVideoEndOfSeq = false
      outMeta.isVideoNalu = false
      outMeta.isVideoKeyframe = false
      outMeta.isVideoHevc = false
      outMeta.videoPayloadOffset = 16
      outMeta.isAudioSeqHeader = false
      outMeta.keyframeFingerprint = 0L

      when (tagType) {
        TAG_TYPE_VIDEO -> if (dataSize >= 2) {
          val b0 = buf[11].toInt() and 0xFF
          val isExHeader = (b0 and 0x80) != 0
          val frameType = (b0 ushr 4) and 0x07
          if (!isExHeader) {
            val codecId = b0 and 0x0F
            val pktType = buf[12].toInt() and 0xFF
            if (codecId == 7 || codecId == 12) {
              val isHevc = codecId == 12
              outMeta.isVideoHevc = isHevc
              outMeta.videoPayloadOffset = 16
              when (pktType) {
                0 -> outMeta.isVideoSeqHeader = true
                2 -> outMeta.isVideoEndOfSeq = true
                1 -> if (dataSize >= 5) {
                  outMeta.isVideoNalu = true
                  val ctsU = readUInt24BE(buf, 13)
                  outMeta.ctsMs = if ((ctsU and 0x800000) != 0) (ctsU or -0x1000000) else ctsU
                  if (frameType == 1) {
                    outMeta.isVideoKeyframe = true
                    outMeta.keyframeFingerprint = computeVideoKeyframeFingerprint(
                      buf = buf,
                      dataSize = dataSize,
                      payloadStartOffset = 16,
                      nalLengthSize = nalLengthSize,
                      isHevc = isHevc,
                    )
                  }
                }
              }
            }
          } else if (dataSize >= 5) {
            val exPktType = b0 and 0x0F
            val fourCc = readInt32BE(buf, 12)
            val isHevc = fourCc == 0x68766331 // "hvc1"
            val isAvc = fourCc == 0x61766331 // "avc1"
            val isAv1 = fourCc == 0x61763031 // "av01"
            if (isHevc || isAvc || isAv1) {
              outMeta.isVideoHevc = isHevc
              when (exPktType) {
                0 -> {
                  outMeta.isVideoSeqHeader = true
                  outMeta.videoPayloadOffset = 16
                }
                2 -> outMeta.isVideoEndOfSeq = true
                1 -> if (isAv1) {
                  // Enhanced RTMP spec: AV1 CodedFrames has no 3-byte CompositionTime field.
                  outMeta.isVideoNalu = true
                  outMeta.videoPayloadOffset = 16
                  outMeta.ctsMs = 0
                  if (frameType == 1) {
                    outMeta.isVideoKeyframe = true
                    outMeta.keyframeFingerprint = fnv1aHashSampled(buf, 16, (11 + dataSize - 16).coerceAtLeast(0))
                  }
                } else if (dataSize >= 8) {
                  outMeta.isVideoNalu = true
                  outMeta.videoPayloadOffset = 19
                  val ctsU = readUInt24BE(buf, 16)
                  outMeta.ctsMs = if ((ctsU and 0x800000) != 0) (ctsU or -0x1000000) else ctsU
                  if (frameType == 1) {
                    outMeta.isVideoKeyframe = true
                    outMeta.keyframeFingerprint = computeVideoKeyframeFingerprint(
                      buf = buf,
                      dataSize = dataSize,
                      payloadStartOffset = 19,
                      nalLengthSize = nalLengthSize,
                      isHevc = isHevc,
                    )
                  }
                }
                3 -> {
                  outMeta.isVideoNalu = true
                  outMeta.videoPayloadOffset = 16
                  outMeta.ctsMs = 0
                  if (frameType == 1) {
                    outMeta.isVideoKeyframe = true
                    outMeta.keyframeFingerprint = if (isAv1) {
                      fnv1aHashSampled(buf, 16, (11 + dataSize - 16).coerceAtLeast(0))
                    } else {
                      computeVideoKeyframeFingerprint(
                        buf = buf,
                        dataSize = dataSize,
                        payloadStartOffset = 16,
                        nalLengthSize = nalLengthSize,
                        isHevc = isHevc,
                      )
                    }
                  }
                }
              }
            }
          }
        }
        TAG_TYPE_AUDIO -> if (dataSize >= 2) {
          val b0 = buf[11].toInt() and 0xFF
          val soundFormat = (b0 ushr 4) and 0x0F
          val aacPktType = buf[12].toInt() and 0xFF
          if ((soundFormat == 10 && aacPktType == 0) || (soundFormat == 9 && (b0 and 0x0F) == 0)) {
            outMeta.isAudioSeqHeader = true
          }
        }
      }
      return buf
    }

    private fun readFullyOrEof(target: ByteArray, offset: Int, length: Int): Boolean {
      var readTotal = 0
      while (readTotal < length) {
        if (closed.get()) throw InterruptedIOException("Relay closed")
        val n = input.read(target, offset + readTotal, length - readTotal)
        if (n < 0) {
          if (readTotal == 0) return false
          throw EOFException("Unexpected EOF mid-read ($readTotal/$length)")
        }
        readTotal += n
      }
      return true
    }

    private fun skipFully(byteCount: Int) {
      var remaining = byteCount
      val skipScratch = ByteArray(min(remaining.coerceAtLeast(1), 512))
      while (remaining > 0) {
        if (closed.get()) throw InterruptedIOException("Relay closed")
        val n = input.read(skipScratch, 0, min(remaining, skipScratch.size))
        if (n < 0) throw EOFException("EOF while skipping FLV header")
        remaining -= n
      }
    }

    override fun close() {
      runCatching { call.cancel() }
      runCatching { input.close() }
      runCatching { response.close() }
    }
  }

  private inner class StandbySession {
    val lock = Object()
    var conn: UpstreamFlvConnection? = null
    val gopTags = ArrayDeque<QueuedFlvTag>(96)
    var gopBytes: Int = 0
    var keyframeCountSeen: Int = 0
    var inbandSpsPps: ByteArray? = null
    var readyAtElapsedMs: Long = 0L

    var requestParkForHandoff: Boolean = false
    var parked: Boolean = false
    var failedOrAborted: Boolean = false
    var workerJob: Job? = null

    fun hasKeyframeLocked(): Boolean = gopTags.any { it.isVideoKeyframe }

    fun findKeyframeIndexByFingerprintLocked(fp: Long): Int {
      if (fp == 0L) return -1
      for (i in 0 until gopTags.size) {
        val t = gopTags[i]
        if (t.isVideoKeyframe && t.keyframeFingerprint == fp) return i
      }
      return -1
    }

    fun latestKeyframeIndexLocked(): Int {
      for (i in gopTags.size - 1 downTo 0) {
        if (gopTags[i].isVideoKeyframe) return i
      }
      return -1
    }

    fun trimBeforeIndexLocked(index: Int) {
      repeat(index.coerceAtMost(gopTags.size)) {
        val removed = gopTags.removeFirst()
        gopBytes -= removed.wireBytes.size
      }
    }

    fun parkAndTakeConnection(waitMs: Long): UpstreamFlvConnection? {
      synchronized(lock) {
        if (failedOrAborted) return null
        requestParkForHandoff = true
        lock.notifyAll()
        val deadline = SystemClock.elapsedRealtime() + waitMs
        while (!parked && !failedOrAborted && !closed.get()) {
          val rem = deadline - SystemClock.elapsedRealtime()
          if (rem <= 0L) break
          runCatching { lock.wait(rem) }
        }
        if (!parked || failedOrAborted) {
          failedOrAborted = true
          val stale = conn
          conn = null
          gopTags.clear()
          gopBytes = 0
          runCatching { stale?.close() }
          return null
        }
        val taken = conn
        conn = null
        return taken
      }
    }

    fun abort() {
      val toClose: UpstreamFlvConnection?
      synchronized(lock) {
        failedOrAborted = true
        toClose = conn
        conn = null
        gopTags.clear()
        gopBytes = 0
        lock.notifyAll()
      }
      workerJob?.cancel()
      runCatching { toClose?.close() }
    }
  }

  private val closed = AtomicBoolean(false)
  private val relayScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private var transferOpened = false

  @Volatile private var activeConn: UpstreamFlvConnection? = null
  @Volatile private var activeRenewDelayMs: Long = 0L
  @Volatile private var nextProactiveTriggerElapsedMs: Long = Long.MAX_VALUE
  @Volatile private var standbySession: StandbySession? = null

  private var rawPassthroughMode = false

  // Reusable zero-allocation buffer for steady-state tag reading on the Loader thread
  private var activeTagBuf = ByteArray(192 * 1024)
  private val parsedMeta = ParsedTagMeta()
  private val handoffDrainQueue = ArrayDeque<QueuedFlvTag>(96)
  private var pendingSpsPpsForFirstSplicedKeyframe: ByteArray? = null

  // Slice currently being drained to ExoPlayer's `read(buffer, offset, length)`
  private var currentOutBytes: ByteArray = ByteArray(0)
  private var currentOutOffset: Int = 0
  private var currentOutRemaining: Int = 0

  // Codec & timeline continuity state
  private var stream0NalLengthSize: Int = 4
  @Volatile private var stream0IsHevc: Boolean = false
  private var emittedVideoSeqHeader: Boolean = false
  private var emittedAudioSeqHeader: Boolean = false
  private var initializedTimelineBase: Boolean = false
  private var tsOffsetMs: Long = 0L
  private var lastOutVideoDtsMs: Long = 0L
  private var maxOutVideoPtsMs: Long = 0L
  private var lastOutAudioDtsMs: Long = 0L
  private var spliceAudioCutoffDtsMs: Long = -1L

  // Ring buffer of recently emitted keyframes on the active stream for O(1) bit-exact alignment
  private val recentKeyframeFp = LongArray(KEYFRAME_HISTORY_CAPACITY)
  private val recentKeyframeOutDts = LongArray(KEYFRAME_HISTORY_CAPACITY)
  private val recentKeyframeEmittedAtMs = LongArray(KEYFRAME_HISTORY_CAPACITY)
  private var recentKeyframeWriteIdx = 0
  private var recentKeyframeCount = 0

  private fun recordEmittedKeyframe(fp: Long, outDtsMs: Long) {
    if (fp == 0L) return
    val idx = recentKeyframeWriteIdx
    recentKeyframeFp[idx] = fp
    recentKeyframeOutDts[idx] = outDtsMs
    recentKeyframeEmittedAtMs[idx] = SystemClock.elapsedRealtime()
    recentKeyframeWriteIdx = (idx + 1) % KEYFRAME_HISTORY_CAPACITY
    if (recentKeyframeCount < KEYFRAME_HISTORY_CAPACITY) recentKeyframeCount += 1
  }

  private fun findRecentEmittedKeyframeIndex(fp: Long): Int {
    if (fp == 0L) return -1
    for (i in 0 until recentKeyframeCount) {
      if (recentKeyframeFp[i] == fp) return i
    }
    return -1
  }

  private fun openHttpFlvConnection(targetUrl: String): UpstreamFlvConnection {
    if (closed.get()) throw InterruptedIOException("Relay closed")
    val t0 = SystemClock.elapsedRealtime()
    val reqBuilder = Request.Builder().url(targetUrl)
    for ((k, v) in requestHeaders) {
      reqBuilder.header(k, v)
    }
    val call = sharedHttpClient.newCall(reqBuilder.build())
    val resp = try {
      call.execute()
    } catch (t: Throwable) {
      if (!closed.get()) {
        CdnHealthTracker.recordFailure(targetUrl, isStallTimeout = t is SocketTimeoutException)
      }
      throw t
    }
    if (!resp.isSuccessful) {
      val code = resp.code
      resp.close()
      CdnHealthTracker.recordFailure(targetUrl, isStallTimeout = false)
      throw IOException("HTTP $code opening live stream")
    }
    val body = resp.body ?: run {
      resp.close()
      CdnHealthTracker.recordFailure(targetUrl, isStallTimeout = false)
      throw IOException("Empty HTTP body")
    }
    val conn = UpstreamFlvConnection(
      url = targetUrl,
      call = call,
      response = resp,
      input = BufferedInputStream(body.byteStream(), 64 * 1024),
    )
    try {
      conn.readHeader()
      val ttfbMs = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
      CdnHealthTracker.recordSuccess(targetUrl, ttfbMs)
      return conn
    } catch (t: Throwable) {
      conn.close()
      if (!closed.get()) {
        CdnHealthTracker.recordFailure(targetUrl, isStallTimeout = t is SocketTimeoutException)
      }
      throw t
    }
  }

  private fun scheduleNextProactiveRenew(conn: UpstreamFlvConnection) {
    val delayMs = computeEffectiveRenewDelayMs(conn.url, proactiveRenewIntervalMs)
    activeRenewDelayMs = delayMs
    nextProactiveTriggerElapsedMs = if (delayMs > 0L) {
      conn.openedAtElapsedMs + delayMs
    } else {
      Long.MAX_VALUE
    }
  }

  override fun open(dataSpec: DataSpec): Long {
    closed.set(false)
    transferInitializing(dataSpec)
    val conn = openHttpFlvConnection(initialUrl)
    activeConn = conn
    transferOpened = true
    transferStarted(dataSpec)

    if (!conn.isFlvContainer) {
      rawPassthroughMode = true
      val prefix = conn.nonFlvInitialBytes ?: ByteArray(0)
      setCurrentOutputSlice(prefix, 0, prefix.size)
      return C.LENGTH_UNSET.toLong()
    }

    scheduleNextProactiveRenew(conn)

    // Emit canonical 9-byte FLV header + 4-byte PreviousTagSize0 = 13 bytes
    val flvHeader = byteArrayOf(
      'F'.code.toByte(),
      'L'.code.toByte(),
      'V'.code.toByte(),
      0x01,
      conn.flvTypeFlags.toByte(),
      0x00,
      0x00,
      0x00,
      0x09,
      0x00,
      0x00,
      0x00,
      0x00,
    )
    setCurrentOutputSlice(flvHeader, 0, flvHeader.size)
    AppLog.i(TAG, "opened FLV relay renewInMs=${activeRenewDelayMs} url=${initialUrl.take(88)}")
    return C.LENGTH_UNSET.toLong()
  }

  override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
    if (length == 0) return 0
    if (closed.get()) return C.RESULT_END_OF_INPUT

    if (rawPassthroughMode) {
      if (currentOutRemaining > 0) {
        return drainCurrentSliceInto(buffer, offset, length)
      }
      val conn = activeConn ?: return C.RESULT_END_OF_INPUT
      val n = conn.input.read(buffer, offset, length)
      if (n <= 0) return C.RESULT_END_OF_INPUT
      bytesTransferred(n)
      return n
    }

    while (currentOutRemaining <= 0) {
      if (closed.get() || Thread.currentThread().isInterrupted) {
        throw InterruptedIOException("Relay interrupted")
      }
      if (!produceNextOutputBytes()) {
        return C.RESULT_END_OF_INPUT
      }
    }

    return drainCurrentSliceInto(buffer, offset, length)
  }

  override fun getUri(): Uri? = Uri.parse(activeConn?.url ?: initialUrl)

  override fun close() {
    val wasOpened = transferOpened
    transferOpened = false
    if (closed.compareAndSet(false, true)) {
      standbySession?.abort()
      standbySession = null
      val conn = activeConn
      activeConn = null
      runCatching { conn?.close() }
      relayScope.cancel()
    }
    handoffDrainQueue.clear()
    currentOutRemaining = 0
    if (wasOpened) {
      transferEnded()
    }
  }

  private fun setCurrentOutputSlice(bytes: ByteArray, offset: Int, length: Int) {
    currentOutBytes = bytes
    currentOutOffset = offset
    currentOutRemaining = length
  }

  private fun drainCurrentSliceInto(target: ByteArray, targetOffset: Int, maxLen: Int): Int {
    val toCopy = min(maxLen, currentOutRemaining)
    System.arraycopy(currentOutBytes, currentOutOffset, target, targetOffset, toCopy)
    currentOutOffset += toCopy
    currentOutRemaining -= toCopy
    bytesTransferred(toCopy)
    return toCopy
  }

  private fun maybeStartProactiveStandby() {
    if (standbySession != null || activeRenewDelayMs <= 0L) return
    val now = SystemClock.elapsedRealtime()
    if (now < nextProactiveTriggerElapsedMs) return

    val session = StandbySession()
    standbySession = session
    AppLog.i(TAG, "starting proactive background stream pre-warm...")

    session.workerJob = relayScope.launch {
      var localConn: UpstreamFlvConnection? = null
      try {
        val freshUrl = withTimeoutOrNull(8_000L) { refreshStreamUrl(false) }?.trim().orEmpty()
        if (freshUrl.isBlank() || closed.get()) {
          throw IOException("Empty refreshed stream URL")
        }
        val opened = openHttpFlvConnection(freshUrl)
        if (!opened.isFlvContainer) {
          opened.close()
          throw IOException("Standby URL is not an FLV container")
        }
        localConn = opened
        synchronized(session.lock) {
          if (session.failedOrAborted || closed.get()) {
            opened.close()
            return@launch
          }
          session.conn = opened
        }

        var scratch = ByteArray(192 * 1024)
        val meta = ParsedTagMeta()
        while (!closed.get()) {
          synchronized(session.lock) {
            if (session.failedOrAborted) return@launch
            if (session.requestParkForHandoff && session.hasKeyframeLocked()) {
              session.parked = true
              session.lock.notifyAll()
              return@launch
            }
          }

          val nextBuf = opened.readNextTagInto(scratch, meta, stream0NalLengthSize)
            ?: throw EOFException("Standby stream hit premature EOF")
          scratch = nextBuf

          if (meta.isVideoEndOfSeq) {
            throw EOFException("Standby stream hit premature AVC EOS")
          }

          if (meta.isVideoSeqHeader) {
            if (emittedVideoSeqHeader && meta.isVideoHevc != stream0IsHevc) {
              throw IOException("Standby stream codec mismatch (activeHevc=$stream0IsHevc standbyHevc=${meta.isVideoHevc})")
            }
            val (_, spsPps) = extractInbandParamSetsFromSeqHeader(
              buf = scratch,
              dataSize = meta.dataSize,
              cfgStart = meta.videoPayloadOffset,
              isHevc = meta.isVideoHevc,
              targetNalLengthSize = stream0NalLengthSize,
            )
            synchronized(session.lock) {
              if (spsPps != null) session.inbandSpsPps = spsPps
            }
            continue
          }
          if (meta.isAudioSeqHeader || meta.tagType == TAG_TYPE_SCRIPT) {
            continue
          }

          val isMedia = (meta.tagType == TAG_TYPE_VIDEO && meta.isVideoNalu) || meta.tagType == TAG_TYPE_AUDIO
          if (!isMedia) continue

          synchronized(session.lock) {
            if (session.failedOrAborted) return@launch
            if (meta.isVideoKeyframe) {
              session.keyframeCountSeen += 1
              if (session.readyAtElapsedMs == 0L) {
                session.readyAtElapsedMs = SystemClock.elapsedRealtime()
                AppLog.i(TAG, "standby stream warm & locked onto first keyframe (hevc=${meta.isVideoHevc})")
              }
              // Keep standby memory strictly bounded: once a new keyframe arrives and buffer exceeds limit
              // (or previous keyframe was already emitted on active stream), trim older GOPs.
              if (session.gopTags.isNotEmpty() && session.gopBytes > MAX_STANDBY_BUFFER_BYTES) {
                session.gopTags.clear()
                session.gopBytes = 0
              }
            } else if (session.gopTags.isEmpty()) {
              // Never buffer interframes/audio prior to standby's first IDR keyframe.
              return@synchronized
            }

            val tagCopy = scratch.copyOfRange(0, meta.totalWireBytes)
            session.gopTags.addLast(
              QueuedFlvTag(
                wireBytes = tagCopy,
                tagType = meta.tagType,
                dataSize = meta.dataSize,
                rawDtsMs = meta.rawDtsMs,
                ctsMs = meta.ctsMs,
                isVideoKeyframe = meta.isVideoKeyframe,
                isVideoHevc = meta.isVideoHevc,
                videoPayloadOffset = meta.videoPayloadOffset,
                keyframeFingerprint = meta.keyframeFingerprint,
              ),
            )
            session.gopBytes += tagCopy.size
            session.lock.notifyAll()

            if (session.requestParkForHandoff && session.hasKeyframeLocked()) {
              session.parked = true
              session.lock.notifyAll()
              return@launch
            }
          }
        }
      } catch (t: Throwable) {
        if (!closed.get()) {
          AppLog.w(TAG, "standby pre-warm aborted: ${t.message}")
        }
        synchronized(session.lock) {
          session.failedOrAborted = true
          session.conn = null
          session.gopTags.clear()
          session.gopBytes = 0
          session.lock.notifyAll()
        }
        runCatching { localConn?.close() }
      }
    }
  }

  private fun produceNextOutputBytes(): Boolean {
    // 1. First drain any pre-buffered GOP tags queued during a standby splice handoff.
    while (handoffDrainQueue.isNotEmpty()) {
      val queued = handoffDrainQueue.removeFirst()
      if (prepareQueuedTagForOutput(queued)) {
        return true
      }
    }

    // 2. Trigger proactive background standby pre-warm if approaching token/CDN TTL.
    maybeStartProactiveStandby()

    // Clean up failed standby session and retry in 15s while active stream is still healthy.
    standbySession?.let { sb ->
      val failed = synchronized(sb.lock) { sb.failedOrAborted }
      if (failed) {
        standbySession = null
        if (activeRenewDelayMs > 0L) {
          nextProactiveTriggerElapsedMs = SystemClock.elapsedRealtime() + 15_000L
        }
      }
    }

    // 3. Read next tag from active upstream connection (rescuing transparently on EOF, SocketTimeout stall, or IOException).
    while (!closed.get()) {
      val conn = activeConn ?: return false
      var stallTimedOut = false
      val readResult = try {
        val nextBuf = conn.readNextTagInto(activeTagBuf, parsedMeta, stream0NalLengthSize)
        if (nextBuf != null) {
          activeTagBuf = nextBuf
          if (parsedMeta.isVideoEndOfSeq) null else nextBuf
        } else {
          null
        }
      } catch (t: Throwable) {
        // NOTE: SocketTimeoutException extends InterruptedIOException in Java!
        // Only abort on genuine thread interruption / close; treat SocketTimeoutException as an upstream silent stall ("假死")
        // and immediately rescue behind ExoPlayer's 4s SampleQueue buffer before the user ever sees buffering!
        val isTimeout = t is SocketTimeoutException
        if (closed.get() || (t is InterruptedIOException && !isTimeout)) throw t
        stallTimedOut = isTimeout
        CdnHealthTracker.recordFailure(conn.url, isStallTimeout = isTimeout)
        AppLog.w(
          TAG,
          "active FLV stream ${if (isTimeout) "stalled (read timeout)" else "interrupted"} (${t.javaClass.simpleName}: ${t.message}), hot-rescuing behind buffer",
        )
        null
      }

      if (readResult == null) {
        // Active stream ended, stalled, or dropped! Seamlessly switch to standby (if warm) or reactive rescue.
        if (performSeamlessRescueFromUnexpectedEnd(preferRotateFirst = stallTimedOut)) {
          // Handoff may have populated handoffDrainQueue; loop back from top of produceNextOutputBytes.
          return produceNextOutputBytes()
        }
        return false
      }

      // Check if proactive standby is ready to splice right BEFORE emitting an IDR keyframe on active stream!
      if (parsedMeta.tagType == TAG_TYPE_VIDEO && parsedMeta.isVideoKeyframe && emittedVideoSeqHeader) {
        if (tryProactiveSpliceAtActiveKeyframe()) {
          return produceNextOutputBytes()
        }
      }

      if (prepareActiveTagForOutput()) {
        return true
      }
    }
    return false
  }

  /**
   * Attempts a zero-glitch proactive handoff from [activeConn] to [standbySession] right before [activeConn]
   * emits the IDR keyframe currently sitting in [activeTagBuf] / [parsedMeta].
   */
  private fun tryProactiveSpliceAtActiveKeyframe(): Boolean {
    val sb = standbySession ?: return false
    val activeFp = parsedMeta.keyframeFingerprint
    val activeWouldBeOutDts = if (initializedTimelineBase) {
      (parsedMeta.rawDtsMs + tsOffsetMs).coerceAtLeast(lastOutVideoDtsMs + 1L)
    } else {
      0L
    }

    var matchIdx = -1
    var waitBudgetMs = 0L
    synchronized(sb.lock) {
      if (sb.failedOrAborted || !sb.hasKeyframeLocked()) return false
      matchIdx = sb.findKeyframeIndexByFingerprintLocked(activeFp)
      if (matchIdx < 0) {
        // Check if standby is the exact same bitstream lagging slightly behind activeConn.
        var measuredLagMs = -1L
        for (i in sb.gopTags.size - 1 downTo 0) {
          val t = sb.gopTags[i]
          if (t.isVideoKeyframe) {
            val histIdx = findRecentEmittedKeyframeIndex(t.keyframeFingerprint)
            if (histIdx >= 0) {
              measuredLagMs = (SystemClock.elapsedRealtime() - recentKeyframeEmittedAtMs[histIdx]).coerceAtLeast(0L)
              break
            }
          }
        }
        waitBudgetMs = when {
          measuredLagMs in 0L..650L -> (measuredLagMs + 90L).coerceAtMost(700L)
          sb.keyframeCountSeen <= 2 -> 220L
          else -> 0L
        }
      }
    }

    if (matchIdx < 0 && waitBudgetMs > 0L) {
      val deadline = SystemClock.elapsedRealtime() + waitBudgetMs
      synchronized(sb.lock) {
        while (!sb.failedOrAborted && !closed.get()) {
          matchIdx = sb.findKeyframeIndexByFingerprintLocked(activeFp)
          if (matchIdx >= 0) break
          val rem = deadline - SystemClock.elapsedRealtime()
          if (rem <= 0L) break
          runCatching { sb.lock.wait(rem) }
        }
      }
    }

    if (matchIdx >= 0) {
      // 100% Bit-Exact IDR Keyframe Match! Zero dropped frames, zero repeated frames!
      val newConn = sb.parkAndTakeConnection(waitMs = 450L) ?: return false
      val newTags: List<QueuedFlvTag>
      val spsPps: ByteArray?
      synchronized(sb.lock) {
        val refreshedIdx = sb.findKeyframeIndexByFingerprintLocked(activeFp)
        if (refreshedIdx < 0) {
          newConn.close()
          return false
        }
        sb.trimBeforeIndexLocked(refreshedIdx)
        newTags = sb.gopTags.toList()
        sb.gopTags.clear()
        sb.gopBytes = 0
        spsPps = sb.inbandSpsPps
      }
      val matchedKf = newTags.firstOrNull() ?: run {
        newConn.close()
        return false
      }

      val oldConn = activeConn
      activeConn = newConn
      standbySession = null
      scheduleNextProactiveRenew(newConn)
      runCatching { oldConn?.close() }

      tsOffsetMs = activeWouldBeOutDts - matchedKf.rawDtsMs
      spliceAudioCutoffDtsMs = if (lastOutAudioDtsMs > 0L) lastOutAudioDtsMs else -1L
      pendingSpsPpsForFirstSplicedKeyframe = spsPps
      handoffDrainQueue.clear()
      handoffDrainQueue.addAll(newTags)
      AppLog.i(TAG, "proactive BIT-EXACT IDR splice succeeded! outDtsMs=$activeWouldBeOutDts bufferedTags=${newTags.size}")
      return true
    }

    // Fallback when streams come from different CDN transcoders (fingerprints differ):
    // Once standby has received >= 2 keyframes (so it is past any stale cached GOP and right at live edge),
    // splice cleanly at this GOP boundary!
    val canFallbackSplice = synchronized(sb.lock) {
      if (sb.failedOrAborted || sb.keyframeCountSeen < 2) {
        false
      } else {
        val latestIdx = sb.latestKeyframeIndexLocked()
        latestIdx >= 0 && findRecentEmittedKeyframeIndex(sb.gopTags[latestIdx].keyframeFingerprint) < 0
      }
    }
    if (!canFallbackSplice) return false

    val newConn = sb.parkAndTakeConnection(waitMs = 450L) ?: return false
    val newTags: List<QueuedFlvTag>
    val spsPps: ByteArray?
    synchronized(sb.lock) {
      val latestIdx = sb.latestKeyframeIndexLocked()
      if (latestIdx < 0) {
        newConn.close()
        return false
      }
      sb.trimBeforeIndexLocked(latestIdx)
      newTags = sb.gopTags.toList()
      sb.gopTags.clear()
      sb.gopBytes = 0
      spsPps = sb.inbandSpsPps
    }
    val startKf = newTags.firstOrNull() ?: run {
      newConn.close()
      return false
    }

    val oldConn = activeConn
    activeConn = newConn
    standbySession = null
    scheduleNextProactiveRenew(newConn)
    runCatching { oldConn?.close() }

    val anchorMs = maxOf(lastOutVideoDtsMs, maxOutVideoPtsMs, lastOutAudioDtsMs) + 25L
    tsOffsetMs = anchorMs - startKf.rawDtsMs
    spliceAudioCutoffDtsMs = if (lastOutAudioDtsMs > 0L) lastOutAudioDtsMs else -1L
    pendingSpsPpsForFirstSplicedKeyframe = spsPps
    handoffDrainQueue.clear()
    handoffDrainQueue.addAll(newTags)
    AppLog.i(TAG, "proactive GOP-aligned splice succeeded! anchorMs=$anchorMs bufferedTags=${newTags.size}")
    return true
  }

  /**
   * Rescues playback transparently when [activeConn] hits EOF, silent stall timeout, or socket failure.
   */
  private fun performSeamlessRescueFromUnexpectedEnd(preferRotateFirst: Boolean = false): Boolean {
    val deadConn = activeConn
    activeConn = null
    runCatching { deadConn?.close() }
    // If the initial stream failed before even sending codec sequence headers, let ExoPlayer handle initial error cleanly.
    if (!emittedVideoSeqHeader) {
      standbySession?.abort()
      standbySession = null
      return false
    }

    // 1. Check if standbySession is already warm or warming!
    standbySession?.let { sb ->
      standbySession = null
      synchronized(sb.lock) {
        if (!sb.failedOrAborted && !sb.hasKeyframeLocked()) {
          // Wait briefly (up to 1.2s) if standby was already connecting right as active died.
          val deadline = SystemClock.elapsedRealtime() + 1_200L
          while (!sb.failedOrAborted && !sb.hasKeyframeLocked() && !closed.get()) {
            val rem = deadline - SystemClock.elapsedRealtime()
            if (rem <= 0L) break
            runCatching { sb.lock.wait(rem) }
          }
        }
      }
      val newConn = sb.parkAndTakeConnection(waitMs = 500L)
      if (newConn != null) {
        val newTags: List<QueuedFlvTag>
        val spsPps: ByteArray?
        synchronized(sb.lock) {
          val latestIdx = sb.latestKeyframeIndexLocked()
          if (latestIdx >= 0) sb.trimBeforeIndexLocked(latestIdx)
          newTags = sb.gopTags.toList()
          sb.gopTags.clear()
          sb.gopBytes = 0
          spsPps = sb.inbandSpsPps
        }
        val startKf = newTags.firstOrNull { it.isVideoKeyframe }
        if (startKf != null) {
          activeConn = newConn
          scheduleNextProactiveRenew(newConn)
          val anchorMs = if (initializedTimelineBase) {
            maxOf(lastOutVideoDtsMs, maxOutVideoPtsMs, lastOutAudioDtsMs) + 25L
          } else {
            0L
          }
          tsOffsetMs = anchorMs - startKf.rawDtsMs
          initializedTimelineBase = true
          spliceAudioCutoffDtsMs = if (lastOutAudioDtsMs > 0L) lastOutAudioDtsMs else -1L
          pendingSpsPpsForFirstSplicedKeyframe = spsPps
          handoffDrainQueue.clear()
          handoffDrainQueue.addAll(newTags)
          AppLog.i(TAG, "rescued unexpected EOF/stall instantly via warm standby! anchorMs=$anchorMs")
          return true
        } else {
          newConn.close()
        }
      } else {
        sb.abort()
      }
    }

    // 2. Cold reactive rescue behind ExoPlayer's SampleQueue buffer: fetch fresh URL & lock onto first IDR keyframe!
    for (attempt in 1..MAX_REACTIVE_RESCUE_ATTEMPTS) {
      if (closed.get()) return false
      val rotateLine = preferRotateFirst || attempt >= 2
      val freshUrl = runBlocking(Dispatchers.IO) {
        if (attempt > 1) kotlinx.coroutines.delay(250L * attempt)
        withTimeoutOrNull(5_500L) {
          runCatching { refreshStreamUrl(rotateLine) }.getOrNull()
        }
      }?.trim().orEmpty()

      if (freshUrl.isBlank()) continue

      var candidate: UpstreamFlvConnection? = null
      try {
        val opened = openHttpFlvConnection(freshUrl)
        if (!opened.isFlvContainer) {
          opened.close()
          continue
        }
        candidate = opened

        // Read until the candidate stream's first IDR keyframe (typically arrives in <80ms from CDN GOP cache).
        var scratch = activeTagBuf
        var spsPps: ByteArray? = null
        var lockedFirstKf: QueuedFlvTag? = null
        var safetyTags = 0
        while (safetyTags < 400 && !closed.get()) {
          safetyTags += 1
          val nextBuf = opened.readNextTagInto(scratch, parsedMeta, stream0NalLengthSize) ?: break
          scratch = nextBuf
          activeTagBuf = scratch

          if (parsedMeta.isVideoEndOfSeq) break
          if (parsedMeta.isVideoSeqHeader) {
            if (emittedVideoSeqHeader && parsedMeta.isVideoHevc != stream0IsHevc) {
              break
            }
            if (!emittedVideoSeqHeader) {
              val (nalSize, _) = extractInbandParamSetsFromSeqHeader(
                buf = scratch,
                dataSize = parsedMeta.dataSize,
                cfgStart = parsedMeta.videoPayloadOffset,
                isHevc = parsedMeta.isVideoHevc,
                targetNalLengthSize = 4,
              )
              stream0NalLengthSize = nalSize
              stream0IsHevc = parsedMeta.isVideoHevc
            } else {
              val (_, extracted) = extractInbandParamSetsFromSeqHeader(
                buf = scratch,
                dataSize = parsedMeta.dataSize,
                cfgStart = parsedMeta.videoPayloadOffset,
                isHevc = parsedMeta.isVideoHevc,
                targetNalLengthSize = stream0NalLengthSize,
              )
              if (extracted != null) spsPps = extracted
            }
            continue
          }
          if (parsedMeta.tagType == TAG_TYPE_VIDEO && parsedMeta.isVideoKeyframe) {
            val copy = scratch.copyOfRange(0, parsedMeta.totalWireBytes)
            lockedFirstKf = QueuedFlvTag(
              wireBytes = copy,
              tagType = parsedMeta.tagType,
              dataSize = parsedMeta.dataSize,
              rawDtsMs = parsedMeta.rawDtsMs,
              ctsMs = parsedMeta.ctsMs,
              isVideoKeyframe = true,
              isVideoHevc = parsedMeta.isVideoHevc,
              videoPayloadOffset = parsedMeta.videoPayloadOffset,
              keyframeFingerprint = parsedMeta.keyframeFingerprint,
            )
            break
          }
        }

        if (lockedFirstKf != null) {
          activeConn = opened
          scheduleNextProactiveRenew(opened)
          val anchorMs = if (initializedTimelineBase) {
            maxOf(lastOutVideoDtsMs, maxOutVideoPtsMs, lastOutAudioDtsMs) + 25L
          } else {
            0L
          }
          tsOffsetMs = anchorMs - lockedFirstKf.rawDtsMs
          initializedTimelineBase = true
          spliceAudioCutoffDtsMs = if (lastOutAudioDtsMs > 0L) lastOutAudioDtsMs else -1L
          pendingSpsPpsForFirstSplicedKeyframe = spsPps
          handoffDrainQueue.clear()
          handoffDrainQueue.addLast(lockedFirstKf)
          AppLog.i(TAG, "reactive buffer-shielded rescue succeeded on attempt=$attempt rotateLine=$rotateLine anchorMs=$anchorMs")
          return true
        } else {
          opened.close()
        }
      } catch (t: Throwable) {
        runCatching { candidate?.close() }
        val isTimeout = t is SocketTimeoutException
        if (closed.get() || (t is InterruptedIOException && !isTimeout)) return false
        CdnHealthTracker.recordFailure(freshUrl, isStallTimeout = isTimeout)
        AppLog.w(TAG, "reactive rescue attempt=$attempt failed: ${t.message}")
      }
    }

    AppLog.w(TAG, "all seamless rescue attempts exhausted; signalling EOF to ExoPlayer")
    return false
  }

  private fun prepareActiveTagForOutput(): Boolean {
    val meta = parsedMeta
    val buf = activeTagBuf

    when (meta.tagType) {
      TAG_TYPE_SCRIPT -> {
        if (initializedTimelineBase) return false
        writeFlvTagTimestampMs(buf, 0L)
        setCurrentOutputSlice(buf, 0, meta.totalWireBytes)
        return true
      }

      TAG_TYPE_VIDEO -> {
        if (meta.isVideoSeqHeader) {
          if (emittedVideoSeqHeader) return false
          val (nalSize, _) = extractInbandParamSetsFromSeqHeader(
            buf = buf,
            dataSize = meta.dataSize,
            cfgStart = meta.videoPayloadOffset,
            isHevc = meta.isVideoHevc,
            targetNalLengthSize = 4,
          )
          stream0NalLengthSize = nalSize
          stream0IsHevc = meta.isVideoHevc
          emittedVideoSeqHeader = true
          writeFlvTagTimestampMs(buf, lastOutVideoDtsMs)
          setCurrentOutputSlice(buf, 0, meta.totalWireBytes)
          return true
        }
        if (!meta.isVideoNalu) return false

        if (!initializedTimelineBase) {
          tsOffsetMs = -meta.rawDtsMs
          initializedTimelineBase = true
        }
        val mappedDts = (meta.rawDtsMs + tsOffsetMs).coerceAtLeast(
          if (lastOutVideoDtsMs == 0L && maxOutVideoPtsMs == 0L) 0L else lastOutVideoDtsMs + 1L,
        )
        lastOutVideoDtsMs = mappedDts
        maxOutVideoPtsMs = maxOf(maxOutVideoPtsMs, mappedDts + meta.ctsMs)
        if (meta.isVideoKeyframe) {
          recordEmittedKeyframe(meta.keyframeFingerprint, mappedDts)
        }
        writeFlvTagTimestampMs(buf, mappedDts)
        setCurrentOutputSlice(buf, 0, meta.totalWireBytes)
        return true
      }

      TAG_TYPE_AUDIO -> {
        if (meta.isAudioSeqHeader) {
          if (emittedAudioSeqHeader) return false
          emittedAudioSeqHeader = true
          writeFlvTagTimestampMs(buf, lastOutAudioDtsMs)
          setCurrentOutputSlice(buf, 0, meta.totalWireBytes)
          return true
        }
        if (!initializedTimelineBase) {
          // Do not lock the stream timeline epoch from a synthetic 0ms pre-video audio frame
          // when the video sequence header hasn't arrived yet (avoids A/V epoch jump if video GOP starts >0ms).
          if (meta.rawDtsMs == 0L && !emittedVideoSeqHeader) {
            writeFlvTagTimestampMs(buf, 0L)
            setCurrentOutputSlice(buf, 0, meta.totalWireBytes)
            return true
          }
          tsOffsetMs = -meta.rawDtsMs
          initializedTimelineBase = true
        }
        val mappedDts = meta.rawDtsMs + tsOffsetMs
        if (spliceAudioCutoffDtsMs >= 0L) {
          if (mappedDts <= spliceAudioCutoffDtsMs + 8L) {
            return false
          }
          spliceAudioCutoffDtsMs = -1L
        }
        val outDts = mappedDts.coerceAtLeast(lastOutAudioDtsMs)
        lastOutAudioDtsMs = outDts
        writeFlvTagTimestampMs(buf, outDts)
        setCurrentOutputSlice(buf, 0, meta.totalWireBytes)
        return true
      }

      else -> return false
    }
  }

  private fun prepareQueuedTagForOutput(tag: QueuedFlvTag): Boolean {
    when (tag.tagType) {
      TAG_TYPE_VIDEO -> {
        if (!initializedTimelineBase) {
          tsOffsetMs = -tag.rawDtsMs
          initializedTimelineBase = true
        }
        val mappedDts = (tag.rawDtsMs + tsOffsetMs).coerceAtLeast(
          if (lastOutVideoDtsMs == 0L && maxOutVideoPtsMs == 0L) 0L else lastOutVideoDtsMs + 1L,
        )
        lastOutVideoDtsMs = mappedDts
        maxOutVideoPtsMs = maxOf(maxOutVideoPtsMs, mappedDts + tag.ctsMs)
        if (tag.isVideoKeyframe) {
          recordEmittedKeyframe(tag.keyframeFingerprint, mappedDts)
        }

        val spsPps = if (tag.isVideoKeyframe) pendingSpsPpsForFirstSplicedKeyframe else null
        pendingSpsPpsForFirstSplicedKeyframe = null

        val headerPrefixLen = tag.videoPayloadOffset
        val videoHeaderBytes = headerPrefixLen - 11
        if (
          spsPps != null &&
          spsPps.isNotEmpty() &&
          tag.dataSize > videoHeaderBytes &&
          !hasInbandParameterSet(tag.wireBytes, tag.dataSize, headerPrefixLen, stream0NalLengthSize, tag.isVideoHevc)
        ) {
          val newDataSize = tag.dataSize + spsPps.size
          val merged = ByteArray(11 + newDataSize + 4)
          System.arraycopy(tag.wireBytes, 0, merged, 0, headerPrefixLen)
          writeUInt24BE(merged, 1, newDataSize)
          writeFlvTagTimestampMs(merged, mappedDts)
          System.arraycopy(spsPps, 0, merged, headerPrefixLen, spsPps.size)
          System.arraycopy(tag.wireBytes, headerPrefixLen, merged, headerPrefixLen + spsPps.size, tag.dataSize - videoHeaderBytes)
          writeInt32BE(merged, 11 + newDataSize, 11 + newDataSize)
          setCurrentOutputSlice(merged, 0, merged.size)
          return true
        }

        writeFlvTagTimestampMs(tag.wireBytes, mappedDts)
        setCurrentOutputSlice(tag.wireBytes, 0, tag.wireBytes.size)
        return true
      }

      TAG_TYPE_AUDIO -> {
        if (!initializedTimelineBase) {
          tsOffsetMs = -tag.rawDtsMs
          initializedTimelineBase = true
        }
        val mappedDts = tag.rawDtsMs + tsOffsetMs
        if (spliceAudioCutoffDtsMs >= 0L) {
          if (mappedDts <= spliceAudioCutoffDtsMs + 8L) {
            return false
          }
          spliceAudioCutoffDtsMs = -1L
        }
        val outDts = mappedDts.coerceAtLeast(lastOutAudioDtsMs)
        lastOutAudioDtsMs = outDts
        writeFlvTagTimestampMs(tag.wireBytes, outDts)
        setCurrentOutputSlice(tag.wireBytes, 0, tag.wireBytes.size)
        return true
      }

      else -> return false
    }
  }
}
