package cattv.ui.player

import android.net.Uri
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import cattv.net.CdnHealthTracker
import cattv.net.SharedOkHttp
import cattv.util.AppLog
import cattv.util.suspendRunCatching
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal class FlvOpenHttpException(val status: Int) : IOException("HTTP $status opening live stream")

internal fun isLiveHttpFlvUrl(url: String): Boolean {
  val path = url.substringBefore('?').substringBefore('#').lowercase()
  return path.endsWith(".flv") || path.endsWith(".xs")
}

internal fun redactStreamUrlForLog(url: String): String {
  val stripped = url.substringBefore('?').substringBefore('#')
  return if (stripped.length < url.length) "$stripped?<redacted>" else stripped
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
  private val maxStandbyBufferBytes: Int = DEFAULT_MAX_STANDBY_BUFFER_BYTES,
  private val refreshStreamUrl: suspend (rotateLine: Boolean) -> String?,
) : BaseDataSource(/* isNetwork = */ true) {

  private enum class VideoCodecKind {
    AVC,
    HEVC_HVCC,
    HEVC_ANNEXB,
    AV1,
    UNKNOWN,
  }

  companion object {
    private const val TAG = "CatTV-FlvRelay"

    private const val TAG_TYPE_AUDIO = 8
    private const val TAG_TYPE_VIDEO = 9
    private const val TAG_TYPE_SCRIPT = 18

    private const val MAX_SINGLE_TAG_DATA_BYTES = 8 * 1024 * 1024 // 8 MB safety ceiling
    private const val BASE_TAG_BUF_BYTES = 192 * 1024
    private const val DEFAULT_MAX_STANDBY_BUFFER_BYTES = 6 * 1024 * 1024
    private const val MAX_STANDBY_LIFETIME_MS = 18_000L // Prevent lagging standby from burning 2x bandwidth
    private const val MAX_REACTIVE_RESCUE_ATTEMPTS = 3
    private const val MAX_REACTIVE_RESCUE_WALL_MS = 7_500L // Stay strictly inside StreamPlayer's 10s buffering watchdog
    private const val MAX_REACTIVE_KEYFRAME_SCAN_TAGS = 900
    private const val KEYFRAME_HISTORY_CAPACITY = 32
    private const val TIMESTAMP_BACKWARDS_RESET_THRESHOLD_MS = 10_000L
    private const val MIN_CLAMPED_CTS_MS = -1_000
    private const val MAX_CLAMPED_CTS_MS = 3_000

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

    private fun readNalLengthBE(buf: ByteArray, off: Int, nalLengthSize: Int): Int {
      var len = 0
      for (i in 0 until nalLengthSize) {
        len = (len shl 8) or (buf[off + i].toInt() and 0xFF)
      }
      return len
    }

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
      // Wrap cleanly modulo 2^32; paired HevcFlvExtractor unwraps full unsigned 32-bit rollovers seamlessly.
      val wrapped = (dtsMs.coerceAtLeast(0L) and 0xFFFFFFFFL).toInt()
      buf[4] = ((wrapped ushr 16) and 0xFF).toByte()
      buf[5] = ((wrapped ushr 8) and 0xFF).toByte()
      buf[6] = (wrapped and 0xFF).toByte()
      buf[7] = ((wrapped ushr 24) and 0xFF).toByte()
      buf[8] = 0
      buf[9] = 0
      buf[10] = 0
    }

    private fun looksLikeAnnexB(buf: ByteArray, start: Int, end: Int): Boolean {
      if (end - start >= 4 &&
        buf[start].toInt() == 0 &&
        buf[start + 1].toInt() == 0 &&
        buf[start + 2].toInt() == 0 &&
        buf[start + 3].toInt() == 1
      ) {
        return true
      }
      if (end - start >= 3 &&
        buf[start].toInt() == 0 &&
        buf[start + 1].toInt() == 0 &&
        buf[start + 2].toInt() == 1
      ) {
        return true
      }
      return false
    }

    private fun isValidLengthPrefixed(buf: ByteArray, start: Int, end: Int, nalLengthSize: Int): Boolean =
      isValidLengthPrefixedNalStream(buf, start, end, nalLengthSize)

    private inline fun forEachAnnexBNal(
      buf: ByteArray,
      start: Int,
      end: Int,
      action: (nalStart: Int, nalLen: Int) -> Boolean,
    ) {
      var pos = start
      var curNalStart = -1
      while (pos + 2 < end) {
        if (buf[pos].toInt() == 0 && buf[pos + 1].toInt() == 0) {
          val startCodeLen = when {
            pos + 3 < end && buf[pos + 2].toInt() == 0 && buf[pos + 3].toInt() == 1 -> 4
            buf[pos + 2].toInt() == 1 -> 3
            else -> 0
          }
          if (startCodeLen > 0) {
            if (curNalStart >= 0 && pos > curNalStart) {
              if (action(curNalStart, pos - curNalStart)) return
            }
            curNalStart = pos + startCodeLen
            pos = curNalStart
            continue
          }
        }
        pos += 1
      }
      if (curNalStart >= 0 && end > curNalStart) {
        action(curNalStart, end - curNalStart)
      }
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

    private fun isKeyframeSliceByte(firstNalByte: Int, isHevc: Boolean): Boolean {
      return if (isHevc) {
        val nalType = (firstNalByte ushr 1) and 0x3F
        nalType in 16..21
      } else {
        (firstNalByte and 0x1F) == 5
      }
    }

    private fun isParamSetByte(firstNalByte: Int, isHevc: Boolean): Boolean {
      return if (isHevc) {
        val nalType = (firstNalByte ushr 1) and 0x3F
        nalType == 32 || nalType == 33 || nalType == 34 // VPS / SPS / PPS
      } else {
        (firstNalByte and 0x1F) == 7 // SPS
      }
    }

    /**
     * Computes a 64-bit fingerprint specifically over the keyframe slice NALU:
     * - AVC: H.264 IDR slice (`nal_unit_type == 5`)
     * - HEVC (HVCC or Annex-B): H.265 IRAP slice (`nal_unit_type in 16..21`, BLA/IDR/CRA)
     * - AV1: OBU payload hash
     * so two CDN streams match bit-for-bit even if one injects SEI/AUD/VPS/SPS/PPS NALUs before the slice.
     */
    private fun computeVideoKeyframeFingerprint(
      buf: ByteArray,
      dataSize: Int,
      payloadStartOffset: Int,
      nalLengthSize: Int,
      codecKind: VideoCodecKind,
    ): Long {
      val payloadEnd = 11 + dataSize
      if (payloadStartOffset >= payloadEnd) return 0L
      if (codecKind == VideoCodecKind.AV1 || codecKind == VideoCodecKind.UNKNOWN) {
        return fnv1aHashSampled(buf, payloadStartOffset, payloadEnd - payloadStartOffset)
      }
      val isHevc = codecKind == VideoCodecKind.HEVC_HVCC || codecKind == VideoCodecKind.HEVC_ANNEXB
      val useAnnexB = codecKind == VideoCodecKind.HEVC_ANNEXB ||
        (looksLikeAnnexB(buf, payloadStartOffset, payloadEnd) && !isValidLengthPrefixed(buf, payloadStartOffset, payloadEnd, nalLengthSize))

      if (useAnnexB) {
        var foundFp = 0L
        forEachAnnexBNal(buf, payloadStartOffset, payloadEnd) { nalStart, nalLen ->
          val b = buf[nalStart].toInt() and 0xFF
          if (isKeyframeSliceByte(b, isHevc)) {
            foundFp = fnv1aHashSampled(buf, nalStart, nalLen)
            true
          } else {
            false
          }
        }
        if (foundFp != 0L) return foundFp
      } else if (nalLengthSize in 1..4 && payloadStartOffset + nalLengthSize + 1 <= payloadEnd) {
        var pos = payloadStartOffset
        while (pos + nalLengthSize + 1 <= payloadEnd) {
          val nalLen = readNalLengthBE(buf, pos, nalLengthSize)
          if (nalLen <= 0 || nalLen > payloadEnd - pos - nalLengthSize) break
          val b = buf[pos + nalLengthSize].toInt() and 0xFF
          if (isKeyframeSliceByte(b, isHevc)) {
            return fnv1aHashSampled(buf, pos + nalLengthSize, nalLen)
          }
          pos += nalLengthSize + nalLen
        }
      }
      return fnv1aHashSampled(buf, payloadStartOffset, (payloadEnd - payloadStartOffset).coerceAtLeast(0))
    }

    private fun hasInbandParameterSet(
      buf: ByteArray,
      dataSize: Int,
      payloadStartOffset: Int,
      nalLengthSize: Int,
      codecKind: VideoCodecKind,
    ): Boolean {
      if (codecKind == VideoCodecKind.AV1 || codecKind == VideoCodecKind.UNKNOWN) return true
      val payloadEnd = 11 + dataSize
      if (payloadStartOffset >= payloadEnd) return false
      val isHevc = codecKind == VideoCodecKind.HEVC_HVCC || codecKind == VideoCodecKind.HEVC_ANNEXB
      val useAnnexB = codecKind == VideoCodecKind.HEVC_ANNEXB ||
        (looksLikeAnnexB(buf, payloadStartOffset, payloadEnd) && !isValidLengthPrefixed(buf, payloadStartOffset, payloadEnd, nalLengthSize))

      if (useAnnexB) {
        var found = false
        forEachAnnexBNal(buf, payloadStartOffset, payloadEnd) { nalStart, _ ->
          if (isParamSetByte(buf[nalStart].toInt() and 0xFF, isHevc)) {
            found = true
            true
          } else {
            false
          }
        }
        return found
      }

      if (nalLengthSize !in 1..4 || payloadStartOffset + nalLengthSize + 1 > payloadEnd) return false
      var pos = payloadStartOffset
      while (pos + nalLengthSize + 1 <= payloadEnd) {
        val nalLen = readNalLengthBE(buf, pos, nalLengthSize)
        if (nalLen <= 0 || nalLen > payloadEnd - pos - nalLengthSize) break
        if (isParamSetByte(buf[pos + nalLengthSize].toInt() and 0xFF, isHevc)) {
          return true
        }
        pos += nalLengthSize + nalLen
      }
      return false
    }

    /**
     * Parses ISO/IEC 14496-15 `AVCDecoderConfigurationRecord` or `HEVCDecoderConfigurationRecord`
     * (or Huya Annex-B HEVC sequence headers) from an FLV Video Sequence Header tag into
     * `(nalLengthSize, inbandParamSetBytes)` formatted with [targetNalLengthSize] byte prefixes.
     */
    private fun extractInbandParamSetsFromSeqHeader(
      buf: ByteArray,
      dataSize: Int,
      cfgStart: Int,
      codecKind: VideoCodecKind,
      targetNalLengthSize: Int,
    ): Pair<Int, ByteArray?> {
      val cfgEnd = 11 + dataSize
      if (codecKind == VideoCodecKind.AV1 || codecKind == VideoCodecKind.UNKNOWN) {
        return 4 to null
      }
      if (codecKind == VideoCodecKind.HEVC_ANNEXB) {
        return if (cfgEnd - cfgStart >= 6 && looksLikeAnnexB(buf, cfgStart, cfgEnd)) {
          4 to buf.copyOfRange(cfgStart, cfgEnd)
        } else {
          4 to null
        }
      }
      if (codecKind == VideoCodecKind.HEVC_HVCC) {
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

    private fun parseExpiryTtlMs(raw: String, preferHex: Boolean, nowMs: Long): Long {
      val trimmed = raw.trim()
      if (trimmed.isEmpty()) return 0L
      if (preferHex) {
        val hexSec = trimmed.toLongOrNull(16)
        if (hexSec != null && hexSec in 1_700_000_000L..4_102_444_800L) {
          return (hexSec * 1000L - nowMs).coerceAtLeast(0L)
        }
      }
      val dec = trimmed.toLongOrNull()
      if (dec != null && dec > 0L) {
        return when {
          dec in 60L..86_400L -> dec * 1000L
          dec in 1_700_000_000L..9_999_999_999L -> (dec * 1000L - nowMs).coerceAtLeast(0L)
          dec > 1_000_000_000_000L -> (dec - nowMs).coerceAtLeast(0L)
          else -> 0L
        }
      }
      if (!preferHex) {
        val hexSec = trimmed.toLongOrNull(16)
        if (hexSec != null && hexSec in 1_700_000_000L..4_102_444_800L) {
          return (hexSec * 1000L - nowMs).coerceAtLeast(0L)
        }
      }
      return 0L
    }

    private fun readNalLengthSizeFromSeqHeader(
      buf: ByteArray,
      dataSize: Int,
      cfgStart: Int,
      codecKind: VideoCodecKind,
    ): Int {
      if (codecKind == VideoCodecKind.HEVC_ANNEXB || codecKind == VideoCodecKind.AV1) return 4
      val cfgEnd = 11 + dataSize
      if (cfgStart >= cfgEnd) return 4
      return if (codecKind == VideoCodecKind.HEVC_HVCC) {
        if (cfgEnd - cfgStart < 23) 4 else (buf[cfgStart + 21].toInt() and 0x03) + 1
      } else {
        if (cfgEnd - cfgStart < 7 || (buf[cfgStart].toInt() and 0xFF) != 1) 4 else (buf[cfgStart + 4].toInt() and 0x03) + 1
      }
    }

    private fun computeEffectiveRenewDelayMs(
      url: String,
      configuredIntervalMs: Long,
      serverNowMs: Long = System.currentTimeMillis(),
    ): Long {
      var explicitLeadMs = Long.MAX_VALUE
      runCatching {
        val uri = Uri.parse(url)
        val candidates = listOf(
          uri.getQueryParameter("expire") to false,
          uri.getQueryParameter("expires") to false,
          uri.getQueryParameter("wsTime") to true,
          uri.getQueryParameter("txTime") to true,
        )
        for ((param, preferHex) in candidates) {
          if (param.isNullOrBlank()) continue
          val ttlMs = parseExpiryTtlMs(param, preferHex = preferHex, nowMs = serverNowMs)
          // Support short-TTL tokens (>= 20s) too instead of ignoring 20s..74s tokens.
          if (ttlMs >= 20_000L) {
            val lead = if (ttlMs >= 75_000L) {
              (ttlMs - 65_000L).coerceAtLeast(45_000L)
            } else {
              (ttlMs / 2L).coerceAtLeast(8_000L)
            }
            if (lead < explicitLeadMs) {
              explicitLeadMs = lead
            }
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
    var videoCodecKind: VideoCodecKind = VideoCodecKind.UNKNOWN,
    var videoPayloadOffset: Int = 16,
    var isAudioSeqHeader: Boolean = false,
    var isAudioCoded: Boolean = false,
    var keyframeFingerprint: Long = 0L,
  )

  private class QueuedFlvTag(
    val wireBytes: ByteArray,
    val tagType: Int,
    val dataSize: Int,
    val rawDtsMs: Long,
    val ctsMs: Int,
    val isVideoKeyframe: Boolean,
    val videoCodecKind: VideoCodecKind,
    val videoPayloadOffset: Int,
    val keyframeFingerprint: Long,
    val isVideoSeqHeader: Boolean = false,
    val isAudioSeqHeader: Boolean = false,
  )

  private inner class UpstreamFlvConnection(
    val url: String,
    val call: Call,
    val response: Response,
    val input: InputStream,
    val serverDateEpochMs: Long? = null,
    val openedAtElapsedMs: Long = SystemClock.elapsedRealtime(),
  ) : Closeable {
    var flvTypeFlags: Int = 0x05
      private set
    var isFlvContainer: Boolean = true
      private set
    var nonFlvInitialBytes: ByteArray? = null
      private set

    // Per-connection codec & per-track 32-bit timestamp rollover/reset unwrapping state
    private var detectedHevcAnnexB: Boolean = false
    private val timestampUnwrapper = FlvTimestampUnwrapper(
      backwardsResetThresholdMs = TIMESTAMP_BACKWARDS_RESET_THRESHOLD_MS,
      onLog = { msg -> AppLog.w(TAG, msg) },
    )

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
      // Huya TX/AL/HS CDNs frequently emit video-only FLV header flags (0x01) despite carrying AAC audio tags,
      // and some broken origin muxers emit 0x00. Treat 0x00 as full A/V (0x05) so HevcFlvExtractor keeps the
      // 4-second video probe window; otherwise ensure audio (0x04) without falsely advertising video on audio-only streams.
      flvTypeFlags = if (rawFlags == 0) 0x05 else (rawFlags or 0x04)
      if (rawFlags != flvTypeFlags) {
        AppLog.i(TAG, "normalized FLV header flags 0x${rawFlags.toString(16)} -> 0x${flvTypeFlags.toString(16)} url=${redactStreamUrlForLog(url)}")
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

      val tagType = buf[0].toInt() and 0x1F
      val dataSize = readUInt24BE(buf, 1)
      if (dataSize < 0 || dataSize > MAX_SINGLE_TAG_DATA_BYTES) {
        throw IOException("Abnormal FLV tag type=$tagType dataSize=$dataSize")
      }
      val totalWire = 11 + dataSize + 4
      val maxWire = 11 + MAX_SINGLE_TAG_DATA_BYTES + 4
      if (buf.size < totalWire) {
        val nextCap = minOf((buf.size * 2).coerceAtLeast(totalWire + 4096), maxWire)
        // Only copy the 11 already-read FLV header bytes rather than megabytes of stale trailing bytes.
        val grown = ByteArray(nextCap)
        System.arraycopy(buf, 0, grown, 0, 11)
        buf = grown
      }
      if (!readFullyOrEof(buf, 11, dataSize + 4)) {
        throw EOFException("Truncated FLV tag payload")
      }
      // Normalize trailing PreviousTagSize to exact spec value `11 + dataSize`.
      writeInt32BE(buf, 11 + dataSize, 11 + dataSize)

      val rawTs32Ms = readFlvTagTimestampMs(buf)
      outMeta.tagType = tagType
      outMeta.dataSize = dataSize
      outMeta.totalWireBytes = totalWire
      outMeta.rawDtsMs = rawTs32Ms
      outMeta.ctsMs = 0
      outMeta.isVideoSeqHeader = false
      outMeta.isVideoEndOfSeq = false
      outMeta.isVideoNalu = false
      outMeta.isVideoKeyframe = false
      outMeta.videoCodecKind = VideoCodecKind.UNKNOWN
      outMeta.videoPayloadOffset = 16
      outMeta.isAudioSeqHeader = false
      outMeta.isAudioCoded = false
      outMeta.keyframeFingerprint = 0L

      when (tagType) {
        TAG_TYPE_VIDEO -> if (dataSize >= 2) {
          val b0 = buf[11].toInt() and 0xFF
          val isExHeader = (b0 and 0x80) != 0
          val frameType = (b0 ushr 4) and 0x07
          val payloadEnd = 11 + dataSize
          // Ignore FLV video info/command frames (frameType == 5, e.g. seek start/end) so they never
          // overwrite video sequence headers or feed synthetic ts=0 into the timestamp unwrapper.
          if (frameType == 5) {
            // Skip command frame completely
          } else if (!isExHeader) {
            val codecId = b0 and 0x0F
            val pktType = buf[12].toInt() and 0xFF
            if (codecId == 7 || codecId == 12) {
              val isHevc = codecId == 12
              outMeta.videoPayloadOffset = 16
              when (pktType) {
                0 -> {
                  outMeta.isVideoSeqHeader = true
                  if (isHevc) {
                    detectedHevcAnnexB = looksLikeAnnexB(buf, 16, payloadEnd)
                    outMeta.videoCodecKind = if (detectedHevcAnnexB) VideoCodecKind.HEVC_ANNEXB else VideoCodecKind.HEVC_HVCC
                  } else {
                    outMeta.videoCodecKind = VideoCodecKind.AVC
                  }
                }
                2 -> {
                  outMeta.isVideoEndOfSeq = true
                  outMeta.videoCodecKind = if (isHevc) {
                    if (detectedHevcAnnexB) VideoCodecKind.HEVC_ANNEXB else VideoCodecKind.HEVC_HVCC
                  } else {
                    VideoCodecKind.AVC
                  }
                }
                1 -> if (dataSize >= 5) {
                  val codecKind = if (isHevc) {
                    if (detectedHevcAnnexB || (looksLikeAnnexB(buf, 16, payloadEnd) && !isValidLengthPrefixed(buf, 16, payloadEnd, nalLengthSize))) {
                      detectedHevcAnnexB = true
                      VideoCodecKind.HEVC_ANNEXB
                    } else {
                      VideoCodecKind.HEVC_HVCC
                    }
                  } else {
                    VideoCodecKind.AVC
                  }
                  outMeta.videoCodecKind = codecKind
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
                      codecKind = codecKind,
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
              when (exPktType) {
                0 -> {
                  outMeta.isVideoSeqHeader = true
                  outMeta.videoPayloadOffset = 16
                  outMeta.videoCodecKind = when {
                    isAv1 -> VideoCodecKind.AV1
                    isAvc -> VideoCodecKind.AVC
                    else -> {
                      detectedHevcAnnexB = looksLikeAnnexB(buf, 16, payloadEnd)
                      if (detectedHevcAnnexB) VideoCodecKind.HEVC_ANNEXB else VideoCodecKind.HEVC_HVCC
                    }
                  }
                }
                2 -> {
                  outMeta.isVideoEndOfSeq = true
                  outMeta.videoCodecKind = when {
                    isAv1 -> VideoCodecKind.AV1
                    isAvc -> VideoCodecKind.AVC
                    else -> if (detectedHevcAnnexB) VideoCodecKind.HEVC_ANNEXB else VideoCodecKind.HEVC_HVCC
                  }
                }
                1 -> if (isAv1) {
                  // Enhanced RTMP spec: AV1 CodedFrames has no 3-byte CompositionTime field.
                  outMeta.videoCodecKind = VideoCodecKind.AV1
                  outMeta.isVideoNalu = true
                  outMeta.videoPayloadOffset = 16
                  outMeta.ctsMs = 0
                  if (frameType == 1) {
                    outMeta.isVideoKeyframe = true
                    outMeta.keyframeFingerprint = fnv1aHashSampled(buf, 16, (payloadEnd - 16).coerceAtLeast(0))
                  }
                } else if (dataSize >= 8) {
                  val codecKind = if (isHevc) {
                    if (detectedHevcAnnexB || (looksLikeAnnexB(buf, 19, payloadEnd) && !isValidLengthPrefixed(buf, 19, payloadEnd, nalLengthSize))) {
                      detectedHevcAnnexB = true
                      VideoCodecKind.HEVC_ANNEXB
                    } else {
                      VideoCodecKind.HEVC_HVCC
                    }
                  } else {
                    VideoCodecKind.AVC
                  }
                  outMeta.videoCodecKind = codecKind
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
                      codecKind = codecKind,
                    )
                  }
                }
                3 -> {
                  val codecKind = when {
                    isAv1 -> VideoCodecKind.AV1
                    isAvc -> VideoCodecKind.AVC
                    else -> {
                      if (detectedHevcAnnexB || (looksLikeAnnexB(buf, 16, payloadEnd) && !isValidLengthPrefixed(buf, 16, payloadEnd, nalLengthSize))) {
                        detectedHevcAnnexB = true
                        VideoCodecKind.HEVC_ANNEXB
                      } else {
                        VideoCodecKind.HEVC_HVCC
                      }
                    }
                  }
                  outMeta.videoCodecKind = codecKind
                  outMeta.isVideoNalu = true
                  outMeta.videoPayloadOffset = 16
                  outMeta.ctsMs = 0
                  if (frameType == 1) {
                    outMeta.isVideoKeyframe = true
                    outMeta.keyframeFingerprint = computeVideoKeyframeFingerprint(
                      buf = buf,
                      dataSize = dataSize,
                      payloadStartOffset = 16,
                      nalLengthSize = nalLengthSize,
                      codecKind = codecKind,
                    )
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
          when (soundFormat) {
            10 -> {
              if (aacPktType == 0) outMeta.isAudioSeqHeader = true
              else if (aacPktType == 1 && dataSize > 2) outMeta.isAudioCoded = true
            }
            9 -> {
              val exPktType = b0 and 0x0F
              if (exPktType == 0 && dataSize >= 5) outMeta.isAudioSeqHeader = true
              else if (exPktType == 1 && dataSize > 5) outMeta.isAudioCoded = true
            }
            else -> {
              outMeta.isAudioCoded = true
            }
          }
        }
      }

      // Unwrap 32-bit unsigned rollover and mid-stream encoder resets per track on coded media tags only
      // (never on script data, video command frames, sequence headers, or Enhanced-FLV control packets).
      if (tagType == TAG_TYPE_VIDEO && outMeta.isVideoNalu) {
        outMeta.rawDtsMs = timestampUnwrapper.unwrap(rawTs32Ms, isVideo = true)
      } else if (tagType == TAG_TYPE_AUDIO && outMeta.isAudioCoded) {
        outMeta.rawDtsMs = timestampUnwrapper.unwrap(rawTs32Ms, isVideo = false)
      }

      return buf
    }

    private fun readFullyOrEof(target: ByteArray, offset: Int, length: Int): Boolean {
      var readTotal = 0
      while (readTotal < length) {
        if (closed.get() || Thread.currentThread().isInterrupted) {
          throw InterruptedIOException("Relay closed or interrupted")
        }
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
        if (closed.get() || Thread.currentThread().isInterrupted) {
          throw InterruptedIOException("Relay closed or interrupted")
        }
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
    val createdAtElapsedMs: Long = SystemClock.elapsedRealtime()
    val connectCall = AtomicReference<Call?>(null)
    var conn: UpstreamFlvConnection? = null
    val gopTags = ArrayDeque<QueuedFlvTag>(96)
    var gopBytes: Int = 0
    var keyframeCountSeen: Int = 0
    var inbandSpsPps: ByteArray? = null
    var videoSeqHeaderWire: ByteArray? = null
    var videoSeqPayload: ByteArray? = null
    var audioSeqHeaderWire: ByteArray? = null
    var audioSeqPayload: ByteArray? = null
    var readyAtElapsedMs: Long = 0L

    var requestParkForHandoff: Boolean = false
    var parked: Boolean = false
    var failedOrAborted: Boolean = false
    @Volatile var workerJob: Job? = null

    fun isExpired(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Boolean =
      nowElapsedMs - createdAtElapsedMs > MAX_STANDBY_LIFETIME_MS

    fun hasKeyframeLocked(): Boolean = gopTags.any { it.isVideoKeyframe }

    fun findKeyframeIndexByFingerprintLocked(fp: Long): Int {
      if (fp == 0L) return -1
      for (i in 0 until gopTags.size) {
        val t = gopTags[i]
        if (t.isVideoKeyframe && t.keyframeFingerprint == fp) return i
      }
      return -1
    }

    fun findNextKeyframeIndexLocked(startIndex: Int): Int {
      for (i in startIndex until gopTags.size) {
        if (gopTags[i].isVideoKeyframe) return i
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
      var staleToClose: UpstreamFlvConnection? = null
      val taken: UpstreamFlvConnection?
      synchronized(lock) {
        if (failedOrAborted) return null
        requestParkForHandoff = true
        lock.notifyAll()
        val deadline = SystemClock.elapsedRealtime() + waitMs
        while (!parked && !failedOrAborted && !closed.get() && !Thread.currentThread().isInterrupted) {
          val rem = deadline - SystemClock.elapsedRealtime()
          if (rem <= 0L) break
          try {
            lock.wait(rem)
          } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            break
          }
        }
        if (!parked || failedOrAborted) {
          failedOrAborted = true
          staleToClose = conn
          conn = null
          gopTags.clear()
          gopBytes = 0
          taken = null
        } else {
          taken = conn
          conn = null
        }
      }
      if (staleToClose != null) {
        runCatching { staleToClose?.close() }
      }
      return taken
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
      connectCall.getAndSet(null)?.let { runCatching { it.cancel() } }
      workerJob?.cancel()
      runCatching { toClose?.close() }
    }
  }

  private val closed = AtomicBoolean(false)
  private val inFlightCalls = ConcurrentHashMap.newKeySet<Call>()
  private val activeConnectCall = AtomicReference<Call?>(null)
  private var relayScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private var transferOpened = false

  @Volatile private var currentUri: Uri = Uri.parse(initialUrl)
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
  @Volatile private var stream0NalLengthSize: Int = 4
  @Volatile private var stream0CodecKind: VideoCodecKind = VideoCodecKind.UNKNOWN
  @Volatile private var emittedVideoSeqHeader: Boolean = false
  private var emittedAudioSeqHeader: Boolean = false
  private var lastVideoSeqConfigBytes: ByteArray? = null
  private var lastAudioSeqConfigBytes: ByteArray? = null
  private var initializedTimelineBase: Boolean = false
  private var tsOffsetMs: Long = 0L
  private var lastOutVideoDtsMs: Long = 0L
  private var maxOutVideoPtsMs: Long = 0L
  private var lastOutAudioDtsMs: Long = 0L
  private var spliceAudioCutoffDtsMs: Long = -1L

  // Ring buffer of recently emitted keyframes on the active stream for O(1) bit-exact alignment
  private val recentKeyframeFp = LongArray(KEYFRAME_HISTORY_CAPACITY)
  private val recentKeyframeEmittedAtMs = LongArray(KEYFRAME_HISTORY_CAPACITY)
  private var recentKeyframeWriteIdx = 0
  private var recentKeyframeCount = 0

  private fun recordEmittedKeyframe(fp: Long) {
    if (fp == 0L) return
    val idx = recentKeyframeWriteIdx
    recentKeyframeFp[idx] = fp
    recentKeyframeEmittedAtMs[idx] = SystemClock.elapsedRealtime()
    recentKeyframeWriteIdx = (idx + 1) % KEYFRAME_HISTORY_CAPACITY
    if (recentKeyframeCount < KEYFRAME_HISTORY_CAPACITY) recentKeyframeCount += 1
  }

  private fun findRecentEmittedKeyframeIndex(fp: Long): Int {
    if (fp == 0L || recentKeyframeCount <= 0) return -1
    // Scan newest-first in ring-buffer order so repeat keyframes always match their latest emission time.
    for (offset in 1..recentKeyframeCount) {
      val idx = (recentKeyframeWriteIdx - offset + KEYFRAME_HISTORY_CAPACITY) % KEYFRAME_HISTORY_CAPACITY
      if (recentKeyframeFp[idx] == fp) return idx
    }
    return -1
  }

  private fun openHttpFlvConnection(
    targetUrl: String,
    callSlot: AtomicReference<Call?> = activeConnectCall,
    isAborted: () -> Boolean = { false },
  ): UpstreamFlvConnection {
    if (closed.get() || isAborted() || Thread.currentThread().isInterrupted) {
      throw InterruptedIOException("Relay closed or interrupted")
    }
    val t0 = SystemClock.elapsedRealtime()
    val reqBuilder = Request.Builder().url(targetUrl)
    for ((k, v) in requestHeaders) {
      reqBuilder.header(k, v)
    }
    val call = sharedHttpClient.newCall(reqBuilder.build())
    inFlightCalls.add(call)
    callSlot.set(call)
    if (closed.get() || isAborted() || Thread.currentThread().isInterrupted) {
      callSlot.compareAndSet(call, null)
      inFlightCalls.remove(call)
      runCatching { call.cancel() }
      throw InterruptedIOException("Relay closed or interrupted")
    }

    val future = CompletableFuture<Response>()
    call.enqueue(
      object : Callback {
        override fun onFailure(call: Call, e: IOException) {
          future.completeExceptionally(e)
        }

        override fun onResponse(call: Call, response: Response) {
          if (!future.complete(response)) {
            runCatching { response.close() }
          }
        }
      },
    )

    val resp = try {
      future.get()
    } catch (ie: InterruptedException) {
      future.cancel(false)
      runCatching { call.cancel() }
      Thread.currentThread().interrupt()
      throw InterruptedIOException("HTTP-FLV connect interrupted").apply { initCause(ie) }
    } catch (ee: ExecutionException) {
      val cause = ee.cause ?: ee
      if (!closed.get() && !isAborted() && !Thread.currentThread().isInterrupted) {
        CdnHealthTracker.recordFailure(targetUrl, isStallTimeout = cause is SocketTimeoutException)
      }
      throw cause
    } finally {
      callSlot.compareAndSet(call, null)
      inFlightCalls.remove(call)
    }

    if (closed.get() || isAborted() || Thread.currentThread().isInterrupted) {
      runCatching { resp.close() }
      runCatching { call.cancel() }
      throw InterruptedIOException("Relay closed or interrupted")
    }

    if (!resp.isSuccessful) {
      val code = resp.code
      resp.close()
      CdnHealthTracker.recordFailure(targetUrl, isStallTimeout = false)
      throw FlvOpenHttpException(code)
    }
    val body = resp.body ?: run {
      resp.close()
      CdnHealthTracker.recordFailure(targetUrl, isStallTimeout = false)
      throw IOException("Empty HTTP body")
    }
    val serverDateEpochMs = runCatching { resp.headers.getDate("Date")?.time }.getOrNull()
    val conn = UpstreamFlvConnection(
      url = targetUrl,
      call = call,
      response = resp,
      input = BufferedInputStream(body.byteStream(), 64 * 1024),
      serverDateEpochMs = serverDateEpochMs,
    )
    try {
      conn.readHeader()
      val ttfbMs = (SystemClock.elapsedRealtime() - t0).coerceAtLeast(1L)
      CdnHealthTracker.recordSuccess(targetUrl, ttfbMs)
      return conn
    } catch (t: Throwable) {
      conn.close()
      if (!closed.get() && !isAborted() && !Thread.currentThread().isInterrupted) {
        CdnHealthTracker.recordFailure(targetUrl, isStallTimeout = t is SocketTimeoutException)
      }
      throw t
    }
  }

  private fun scheduleNextProactiveRenew(conn: UpstreamFlvConnection) {
    val serverNowMs = conn.serverDateEpochMs ?: System.currentTimeMillis()
    val delayMs = computeEffectiveRenewDelayMs(conn.url, proactiveRenewIntervalMs, serverNowMs)
    activeRenewDelayMs = delayMs
    nextProactiveTriggerElapsedMs = if (delayMs > 0L) {
      conn.openedAtElapsedMs + delayMs
    } else {
      Long.MAX_VALUE
    }
  }

  private fun resetPerSessionState() {
    standbySession?.abort()
    standbySession = null
    activeConn?.let { runCatching { it.close() } }
    activeConn = null
    relayScope.cancel()
    relayScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    if (activeTagBuf.size > BASE_TAG_BUF_BYTES * 2) {
      activeTagBuf = ByteArray(BASE_TAG_BUF_BYTES)
    }

    currentUri = Uri.parse(initialUrl)
    activeRenewDelayMs = 0L
    nextProactiveTriggerElapsedMs = Long.MAX_VALUE
    rawPassthroughMode = false
    handoffDrainQueue.clear()
    pendingSpsPpsForFirstSplicedKeyframe = null
    currentOutBytes = ByteArray(0)
    currentOutOffset = 0
    currentOutRemaining = 0

    stream0NalLengthSize = 4
    stream0CodecKind = VideoCodecKind.UNKNOWN
    emittedVideoSeqHeader = false
    emittedAudioSeqHeader = false
    lastVideoSeqConfigBytes = null
    lastAudioSeqConfigBytes = null
    initializedTimelineBase = false
    tsOffsetMs = 0L
    lastOutVideoDtsMs = 0L
    maxOutVideoPtsMs = 0L
    lastOutAudioDtsMs = 0L
    spliceAudioCutoffDtsMs = -1L

    recentKeyframeFp.fill(0L)
    recentKeyframeEmittedAtMs.fill(0L)
    recentKeyframeWriteIdx = 0
    recentKeyframeCount = 0
  }

  override fun open(dataSpec: DataSpec): Long {
    resetPerSessionState()
    closed.set(false)
    transferInitializing(dataSpec)
    val conn = openHttpFlvConnection(initialUrl)
    activeConn = conn
    currentUri = Uri.parse(conn.url)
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
    AppLog.i(TAG, "opened FLV relay renewInMs=${activeRenewDelayMs} url=${redactStreamUrlForLog(initialUrl)}")
    return C.LENGTH_UNSET.toLong()
  }

  override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
    if (length == 0) return 0
    if (closed.get()) return C.RESULT_END_OF_INPUT
    if (Thread.currentThread().isInterrupted) {
      throw InterruptedIOException("Relay interrupted")
    }

    if (rawPassthroughMode) {
      if (currentOutRemaining > 0) {
        return drainCurrentSliceInto(buffer, offset, length)
      }
      val conn = activeConn ?: return C.RESULT_END_OF_INPUT
      val n = conn.input.read(buffer, offset, length)
      if (n < 0) return C.RESULT_END_OF_INPUT
      if (n > 0) bytesTransferred(n)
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

  override fun getUri(): Uri = currentUri

  override fun close() {
    val wasOpened = transferOpened
    transferOpened = false
    if (closed.compareAndSet(false, true)) {
      activeConnectCall.getAndSet(null)?.let { runCatching { it.cancel() } }
      for (call in inFlightCalls) {
        runCatching { call.cancel() }
      }
      inFlightCalls.clear()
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

  private fun cleanupFailedStandby(sb: StandbySession, takenConn: UpstreamFlvConnection? = null) {
    if (standbySession === sb) {
      standbySession = null
    }
    sb.abort()
    runCatching { takenConn?.close() }
    if (activeRenewDelayMs > 0L) {
      nextProactiveTriggerElapsedMs = SystemClock.elapsedRealtime() + 15_000L
    }
  }

  private fun enqueueUpdatedSequenceHeadersIfNeeded(
    videoSeqWire: ByteArray?,
    videoSeqPayload: ByteArray?,
    audioSeqWire: ByteArray?,
    audioSeqPayload: ByteArray?,
  ) {
    if (
      videoSeqWire != null &&
      videoSeqPayload != null &&
      lastVideoSeqConfigBytes?.contentEquals(videoSeqPayload) != true
    ) {
      lastVideoSeqConfigBytes = videoSeqPayload
      handoffDrainQueue.addLast(
        QueuedFlvTag(
          wireBytes = videoSeqWire,
          tagType = TAG_TYPE_VIDEO,
          dataSize = videoSeqPayload.size,
          rawDtsMs = 0L,
          ctsMs = 0,
          isVideoKeyframe = false,
          videoCodecKind = stream0CodecKind,
          videoPayloadOffset = 16,
          keyframeFingerprint = 0L,
          isVideoSeqHeader = true,
        ),
      )
    }
    if (
      audioSeqWire != null &&
      audioSeqPayload != null &&
      lastAudioSeqConfigBytes?.contentEquals(audioSeqPayload) != true
    ) {
      lastAudioSeqConfigBytes = audioSeqPayload
      emittedAudioSeqHeader = true
      handoffDrainQueue.addLast(
        QueuedFlvTag(
          wireBytes = audioSeqWire,
          tagType = TAG_TYPE_AUDIO,
          dataSize = audioSeqPayload.size,
          rawDtsMs = 0L,
          ctsMs = 0,
          isVideoKeyframe = false,
          videoCodecKind = VideoCodecKind.UNKNOWN,
          videoPayloadOffset = 16,
          keyframeFingerprint = 0L,
          isAudioSeqHeader = true,
        ),
      )
    }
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
        val freshUrl = withTimeoutOrNull(8_000L) {
          suspendRunCatching { refreshStreamUrl(false) }.getOrNull()
        }?.trim().orEmpty()
        if (freshUrl.isBlank() || closed.get()) {
          throw IOException("Empty refreshed stream URL")
        }
        val opened = openHttpFlvConnection(
          targetUrl = freshUrl,
          callSlot = session.connectCall,
          isAborted = { synchronized(session.lock) { session.failedOrAborted } },
        )
        if (!opened.isFlvContainer) {
          opened.close()
          throw IOException("Standby URL is not an FLV container")
        }
        localConn = opened
        var abortOpened = false
        synchronized(session.lock) {
          if (session.failedOrAborted || closed.get()) {
            abortOpened = true
          } else {
            session.conn = opened
          }
        }
        if (abortOpened) {
          opened.close()
          return@launch
        }

        var scratch = ByteArray(192 * 1024)
        val meta = ParsedTagMeta()
        while (!closed.get()) {
          if (session.isExpired()) {
            throw IOException("Standby exceeded max lifetime (${MAX_STANDBY_LIFETIME_MS}ms)")
          }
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
            throw EOFException("Standby stream hit premature video EOS")
          }

          if (meta.isVideoSeqHeader) {
            if (emittedVideoSeqHeader && meta.videoCodecKind != stream0CodecKind) {
              throw IOException("Standby stream codec mismatch (active=$stream0CodecKind standby=${meta.videoCodecKind})")
            }
            val (srcNalLenSize, spsPps) = extractInbandParamSetsFromSeqHeader(
              buf = scratch,
              dataSize = meta.dataSize,
              cfgStart = meta.videoPayloadOffset,
              codecKind = meta.videoCodecKind,
              targetNalLengthSize = stream0NalLengthSize,
            )
            if (emittedVideoSeqHeader && srcNalLenSize != stream0NalLengthSize) {
              throw IOException("Standby stream nalLengthSize mismatch (active=$stream0NalLengthSize standby=$srcNalLenSize)")
            }
            val seqWire = scratch.copyOfRange(0, meta.totalWireBytes)
            val seqPayload = scratch.copyOfRange(11, 11 + meta.dataSize)
            synchronized(session.lock) {
              if (spsPps != null) session.inbandSpsPps = spsPps
              session.videoSeqHeaderWire = seqWire
              session.videoSeqPayload = seqPayload
            }
            continue
          }
          if (meta.isAudioSeqHeader) {
            val seqWire = scratch.copyOfRange(0, meta.totalWireBytes)
            val seqPayload = scratch.copyOfRange(11, 11 + meta.dataSize)
            synchronized(session.lock) {
              session.audioSeqHeaderWire = seqWire
              session.audioSeqPayload = seqPayload
            }
            continue
          }
          if (meta.tagType == TAG_TYPE_SCRIPT) {
            continue
          }

          val isMedia = (meta.tagType == TAG_TYPE_VIDEO && meta.isVideoNalu) ||
            (meta.tagType == TAG_TYPE_AUDIO && meta.isAudioCoded)
          if (!isMedia) continue

          synchronized(session.lock) {
            if (session.failedOrAborted) return@launch
            if (meta.isVideoKeyframe) {
              session.keyframeCountSeen += 1
              if (session.readyAtElapsedMs == 0L) {
                session.readyAtElapsedMs = SystemClock.elapsedRealtime()
                AppLog.i(TAG, "standby stream warm & locked onto first keyframe (codec=${meta.videoCodecKind})")
              }
            } else if (session.gopTags.isEmpty()) {
              // Never buffer interframes/audio prior to standby's first IDR keyframe.
              return@synchronized
            }

            // Enforce hard RAM ceiling on EVERY tag append (not just keyframes) to prevent OOM on long/high-bitrate GOPs.
            val incomingSize = meta.totalWireBytes
            if (incomingSize > maxStandbyBufferBytes) {
              session.gopTags.clear()
              session.gopBytes = 0
              return@synchronized
            }
            while (session.gopTags.isNotEmpty() && session.gopBytes + incomingSize > maxStandbyBufferBytes) {
              val nextKfIdx = session.findNextKeyframeIndexLocked(startIndex = 1)
              if (nextKfIdx > 0) {
                session.trimBeforeIndexLocked(nextKfIdx)
              } else if (meta.isVideoKeyframe) {
                session.gopTags.clear()
                session.gopBytes = 0
              } else {
                // Single GOP exceeded hard cap; drop partial GOP and wait for next keyframe.
                session.gopTags.clear()
                session.gopBytes = 0
                return@synchronized
              }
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
                videoCodecKind = meta.videoCodecKind,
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
        if (!closed.get() && t !is CancellationException) {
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
        if (t is CancellationException) throw t
      }
    }
  }

  private fun produceNextOutputBytes(): Boolean {
    while (!closed.get() && !Thread.currentThread().isInterrupted) {
      // 1. First drain any pre-buffered GOP tags / updated sequence headers queued during a splice handoff.
      while (handoffDrainQueue.isNotEmpty()) {
        val queued = handoffDrainQueue.removeFirst()
        if (prepareQueuedTagForOutput(queued)) {
          return true
        }
      }

      // 2. Clean up failed or expired standby session and retry in 15s while active stream is still healthy.
      standbySession?.let { sb ->
        val failed = synchronized(sb.lock) { sb.failedOrAborted }
        if (failed || sb.isExpired()) {
          if (!failed) {
            AppLog.w(TAG, "aborting lagging standby after ${MAX_STANDBY_LIFETIME_MS}ms to stop 2x bandwidth usage")
          }
          cleanupFailedStandby(sb)
        }
      }

      // 3. Trigger proactive background standby pre-warm if approaching token/CDN TTL.
      maybeStartProactiveStandby()

      // 4. Read next tag from active upstream connection (rescuing transparently on EOF, SocketTimeout stall, or IOException).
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
        if (closed.get() || Thread.currentThread().isInterrupted || (t is InterruptedIOException && !isTimeout)) throw t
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
          continue
        }
        return false
      }

      // Check if proactive standby is ready to splice right BEFORE emitting an IDR keyframe on active stream!
      if (parsedMeta.tagType == TAG_TYPE_VIDEO && parsedMeta.isVideoKeyframe && emittedVideoSeqHeader) {
        if (tryProactiveSpliceAtActiveKeyframe()) {
          continue
        }
      }

      if (prepareActiveTagForOutput()) {
        return true
      }
    }
    if (!closed.get() && Thread.currentThread().isInterrupted) {
      throw InterruptedIOException("Relay interrupted")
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
        while (!sb.failedOrAborted && !closed.get() && !Thread.currentThread().isInterrupted) {
          matchIdx = sb.findKeyframeIndexByFingerprintLocked(activeFp)
          if (matchIdx >= 0) break
          val rem = deadline - SystemClock.elapsedRealtime()
          if (rem <= 0L) break
          try {
            sb.lock.wait(rem)
          } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            break
          }
        }
      }
    }

    if (matchIdx >= 0) {
      // 100% Bit-Exact IDR Keyframe Match! Zero dropped frames, zero repeated frames!
      val newConn = sb.parkAndTakeConnection(waitMs = 450L)
      if (newConn == null) {
        cleanupFailedStandby(sb)
        return false
      }
      val newTags: List<QueuedFlvTag>
      val spsPps: ByteArray?
      val videoSeqWire: ByteArray?
      val videoSeqPayload: ByteArray?
      val audioSeqWire: ByteArray?
      val audioSeqPayload: ByteArray?
      synchronized(sb.lock) {
        val refreshedIdx = sb.findKeyframeIndexByFingerprintLocked(activeFp)
        if (refreshedIdx < 0) {
          newTags = emptyList()
          spsPps = null
          videoSeqWire = null
          videoSeqPayload = null
          audioSeqWire = null
          audioSeqPayload = null
        } else {
          sb.trimBeforeIndexLocked(refreshedIdx)
          newTags = sb.gopTags.toList()
          sb.gopTags.clear()
          sb.gopBytes = 0
          spsPps = sb.inbandSpsPps
          videoSeqWire = sb.videoSeqHeaderWire
          videoSeqPayload = sb.videoSeqPayload
          audioSeqWire = sb.audioSeqHeaderWire
          audioSeqPayload = sb.audioSeqPayload
        }
      }
      val matchedKf = newTags.firstOrNull()
      if (matchedKf == null) {
        cleanupFailedStandby(sb, newConn)
        return false
      }

      val oldConn = activeConn
      activeConn = newConn
      currentUri = Uri.parse(newConn.url)
      standbySession = null
      scheduleNextProactiveRenew(newConn)
      runCatching { oldConn?.close() }

      tsOffsetMs = activeWouldBeOutDts - matchedKf.rawDtsMs
      spliceAudioCutoffDtsMs = if (lastOutAudioDtsMs > 0L) lastOutAudioDtsMs else -1L
      pendingSpsPpsForFirstSplicedKeyframe = spsPps
      handoffDrainQueue.clear()
      enqueueUpdatedSequenceHeadersIfNeeded(videoSeqWire, videoSeqPayload, audioSeqWire, audioSeqPayload)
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

    val newConn = sb.parkAndTakeConnection(waitMs = 450L)
    if (newConn == null) {
      cleanupFailedStandby(sb)
      return false
    }
    val newTags: List<QueuedFlvTag>
    val spsPps: ByteArray?
    val videoSeqWire: ByteArray?
    val videoSeqPayload: ByteArray?
    val audioSeqWire: ByteArray?
    val audioSeqPayload: ByteArray?
    synchronized(sb.lock) {
      val latestIdx = sb.latestKeyframeIndexLocked()
      if (latestIdx < 0) {
        newTags = emptyList()
        spsPps = null
        videoSeqWire = null
        videoSeqPayload = null
        audioSeqWire = null
        audioSeqPayload = null
      } else {
        sb.trimBeforeIndexLocked(latestIdx)
        newTags = sb.gopTags.toList()
        sb.gopTags.clear()
        sb.gopBytes = 0
        spsPps = sb.inbandSpsPps
        videoSeqWire = sb.videoSeqHeaderWire
        videoSeqPayload = sb.videoSeqPayload
        audioSeqWire = sb.audioSeqHeaderWire
        audioSeqPayload = sb.audioSeqPayload
      }
    }
    val startKf = newTags.firstOrNull()
    if (startKf == null) {
      cleanupFailedStandby(sb, newConn)
      return false
    }

    val oldConn = activeConn
    activeConn = newConn
    currentUri = Uri.parse(newConn.url)
    standbySession = null
    scheduleNextProactiveRenew(newConn)
    runCatching { oldConn?.close() }

    val anchorMs = maxOf(lastOutVideoDtsMs, maxOutVideoPtsMs, lastOutAudioDtsMs) + 25L
    tsOffsetMs = anchorMs - startKf.rawDtsMs
    spliceAudioCutoffDtsMs = if (lastOutAudioDtsMs > 0L) lastOutAudioDtsMs else -1L
    pendingSpsPpsForFirstSplicedKeyframe = spsPps
    handoffDrainQueue.clear()
    enqueueUpdatedSequenceHeadersIfNeeded(videoSeqWire, videoSeqPayload, audioSeqWire, audioSeqPayload)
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
          while (!sb.failedOrAborted && !sb.hasKeyframeLocked() && !closed.get() && !Thread.currentThread().isInterrupted) {
            val rem = deadline - SystemClock.elapsedRealtime()
            if (rem <= 0L) break
            try {
              sb.lock.wait(rem)
            } catch (_: InterruptedException) {
              Thread.currentThread().interrupt()
              break
            }
          }
        }
      }
      val newConn = sb.parkAndTakeConnection(waitMs = 500L)
      if (newConn != null) {
        val newTags: List<QueuedFlvTag>
        val spsPps: ByteArray?
        val videoSeqWire: ByteArray?
        val videoSeqPayload: ByteArray?
        val audioSeqWire: ByteArray?
        val audioSeqPayload: ByteArray?
        synchronized(sb.lock) {
          val latestIdx = sb.latestKeyframeIndexLocked()
          if (latestIdx >= 0) sb.trimBeforeIndexLocked(latestIdx)
          newTags = sb.gopTags.toList()
          sb.gopTags.clear()
          sb.gopBytes = 0
          spsPps = sb.inbandSpsPps
          videoSeqWire = sb.videoSeqHeaderWire
          videoSeqPayload = sb.videoSeqPayload
          audioSeqWire = sb.audioSeqHeaderWire
          audioSeqPayload = sb.audioSeqPayload
        }
        val startKf = newTags.firstOrNull { it.isVideoKeyframe }
        if (startKf != null) {
          activeConn = newConn
          currentUri = Uri.parse(newConn.url)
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
          enqueueUpdatedSequenceHeadersIfNeeded(videoSeqWire, videoSeqPayload, audioSeqWire, audioSeqPayload)
          handoffDrainQueue.addAll(newTags)
          AppLog.i(TAG, "rescued unexpected EOF/stall instantly via warm standby! anchorMs=$anchorMs")
          return true
        } else {
          sb.abort()
          newConn.close()
        }
      } else {
        sb.abort()
      }
    }

    // 2. Cold reactive rescue behind ExoPlayer's SampleQueue buffer: fetch fresh URL & lock onto first IDR keyframe!
    // Enforce a unified wall-clock deadline so retries finish cleanly before StreamPlayer's 10s buffering watchdog fires.
    val rescueDeadlineMs = SystemClock.elapsedRealtime() + MAX_REACTIVE_RESCUE_WALL_MS
    for (attempt in 1..MAX_REACTIVE_RESCUE_ATTEMPTS) {
      if (closed.get()) return false
      if (Thread.currentThread().isInterrupted) {
        throw InterruptedIOException("Reactive rescue interrupted")
      }
      val remainingBudgetMs = rescueDeadlineMs - SystemClock.elapsedRealtime()
      if (remainingBudgetMs < 800L) {
        AppLog.w(TAG, "reactive rescue wall-clock budget exhausted before attempt=$attempt")
        break
      }
      val rotateLine = preferRotateFirst || attempt >= 2
      val freshUrl = try {
        runBlocking(Dispatchers.IO) {
          if (attempt > 1) kotlinx.coroutines.delay(250L * attempt)
          val urlTimeoutMs = (rescueDeadlineMs - SystemClock.elapsedRealtime() - 1_500L).coerceIn(1_200L, 4_500L)
          withTimeoutOrNull(urlTimeoutMs) {
            suspendRunCatching { refreshStreamUrl(rotateLine) }.getOrNull()
          }
        }
      } catch (ie: InterruptedException) {
        Thread.currentThread().interrupt()
        throw InterruptedIOException("Reactive rescue interrupted").apply { initCause(ie) }
      }?.trim().orEmpty()

      if (freshUrl.isBlank()) continue
      if (SystemClock.elapsedRealtime() >= rescueDeadlineMs) break

      var candidate: UpstreamFlvConnection? = null
      try {
        val opened = openHttpFlvConnection(freshUrl)
        if (!opened.isFlvContainer) {
          opened.close()
          continue
        }
        candidate = opened

        // Read until the candidate stream's first IDR keyframe (typically arrives in <80ms from CDN GOP cache,
        // up to 4s GOP = ~420+ tags at 60fps video + 45fps AAC).
        var scratch = activeTagBuf
        var spsPps: ByteArray? = null
        var videoSeqWire: ByteArray? = null
        var videoSeqPayload: ByteArray? = null
        var audioSeqWire: ByteArray? = null
        var audioSeqPayload: ByteArray? = null
        var lockedFirstKf: QueuedFlvTag? = null
        var safetyTags = 0
        while (
          safetyTags < MAX_REACTIVE_KEYFRAME_SCAN_TAGS &&
          SystemClock.elapsedRealtime() < rescueDeadlineMs &&
          !closed.get() &&
          !Thread.currentThread().isInterrupted
        ) {
          safetyTags += 1
          val nextBuf = opened.readNextTagInto(scratch, parsedMeta, stream0NalLengthSize) ?: break
          scratch = nextBuf
          activeTagBuf = scratch

          if (parsedMeta.isVideoEndOfSeq) break
          if (parsedMeta.isVideoSeqHeader) {
            if (emittedVideoSeqHeader && parsedMeta.videoCodecKind != stream0CodecKind) {
              break
            }
            val (srcNalLenSize, extracted) = extractInbandParamSetsFromSeqHeader(
              buf = scratch,
              dataSize = parsedMeta.dataSize,
              cfgStart = parsedMeta.videoPayloadOffset,
              codecKind = parsedMeta.videoCodecKind,
              targetNalLengthSize = stream0NalLengthSize,
            )
            if (emittedVideoSeqHeader && srcNalLenSize != stream0NalLengthSize) {
              break
            }
            if (extracted != null) spsPps = extracted
            videoSeqWire = scratch.copyOfRange(0, parsedMeta.totalWireBytes)
            videoSeqPayload = scratch.copyOfRange(11, 11 + parsedMeta.dataSize)
            continue
          }
          if (parsedMeta.isAudioSeqHeader) {
            audioSeqWire = scratch.copyOfRange(0, parsedMeta.totalWireBytes)
            audioSeqPayload = scratch.copyOfRange(11, 11 + parsedMeta.dataSize)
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
              videoCodecKind = parsedMeta.videoCodecKind,
              videoPayloadOffset = parsedMeta.videoPayloadOffset,
              keyframeFingerprint = parsedMeta.keyframeFingerprint,
            )
            break
          }
        }

        if (lockedFirstKf != null) {
          activeConn = opened
          currentUri = Uri.parse(opened.url)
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
          enqueueUpdatedSequenceHeadersIfNeeded(videoSeqWire, videoSeqPayload, audioSeqWire, audioSeqPayload)
          handoffDrainQueue.addLast(lockedFirstKf)
          AppLog.i(TAG, "reactive buffer-shielded rescue succeeded on attempt=$attempt rotateLine=$rotateLine anchorMs=$anchorMs")
          return true
        } else {
          opened.close()
        }
      } catch (t: Throwable) {
        runCatching { candidate?.close() }
        val isTimeout = t is SocketTimeoutException
        if (closed.get()) return false
        if (Thread.currentThread().isInterrupted || (t is InterruptedIOException && !isTimeout)) {
          throw if (t is InterruptedIOException) t else InterruptedIOException("Reactive rescue interrupted").apply { initCause(t) }
        }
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
          if (emittedVideoSeqHeader && byteSliceEquals(lastVideoSeqConfigBytes, buf, 11, meta.dataSize)) {
            return false
          }
          val payload = buf.copyOfRange(11, 11 + meta.dataSize)
          stream0NalLengthSize = readNalLengthSizeFromSeqHeader(
            buf = buf,
            dataSize = meta.dataSize,
            cfgStart = meta.videoPayloadOffset,
            codecKind = meta.videoCodecKind,
          )
          stream0CodecKind = meta.videoCodecKind
          lastVideoSeqConfigBytes = payload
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
        var rawMapped = meta.rawDtsMs + tsOffsetMs
        if (rawMapped < lastOutVideoDtsMs - TIMESTAMP_BACKWARDS_RESET_THRESHOLD_MS) {
          val anchorMs = maxOf(lastOutVideoDtsMs, maxOutVideoPtsMs, lastOutAudioDtsMs) + 20L
          tsOffsetMs = anchorMs - meta.rawDtsMs
          rawMapped = anchorMs
        }
        val mappedDts = rawMapped.coerceAtLeast(
          if (lastOutVideoDtsMs == 0L && maxOutVideoPtsMs == 0L) 0L else lastOutVideoDtsMs + 1L,
        )
        lastOutVideoDtsMs = mappedDts
        maxOutVideoPtsMs = maxOf(maxOutVideoPtsMs, mappedDts + meta.ctsMs.coerceIn(MIN_CLAMPED_CTS_MS, MAX_CLAMPED_CTS_MS))
        if (meta.isVideoKeyframe) {
          recordEmittedKeyframe(meta.keyframeFingerprint)
        }
        writeFlvTagTimestampMs(buf, mappedDts)
        setCurrentOutputSlice(buf, 0, meta.totalWireBytes)
        return true
      }

      TAG_TYPE_AUDIO -> {
        if (meta.isAudioSeqHeader) {
          if (emittedAudioSeqHeader && byteSliceEquals(lastAudioSeqConfigBytes, buf, 11, meta.dataSize)) {
            return false
          }
          val payload = buf.copyOfRange(11, 11 + meta.dataSize)
          lastAudioSeqConfigBytes = payload
          emittedAudioSeqHeader = true
          writeFlvTagTimestampMs(buf, lastOutAudioDtsMs)
          setCurrentOutputSlice(buf, 0, meta.totalWireBytes)
          return true
        }
        if (!meta.isAudioCoded) return false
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
        var mappedDts = meta.rawDtsMs + tsOffsetMs
        if (mappedDts < lastOutAudioDtsMs - TIMESTAMP_BACKWARDS_RESET_THRESHOLD_MS) {
          val anchorMs = maxOf(lastOutVideoDtsMs, lastOutAudioDtsMs) + 20L
          tsOffsetMs = anchorMs - meta.rawDtsMs
          mappedDts = anchorMs
        }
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
    if (tag.isVideoSeqHeader) {
      writeFlvTagTimestampMs(tag.wireBytes, lastOutVideoDtsMs)
      setCurrentOutputSlice(tag.wireBytes, 0, tag.wireBytes.size)
      return true
    }
    if (tag.isAudioSeqHeader) {
      writeFlvTagTimestampMs(tag.wireBytes, lastOutAudioDtsMs)
      setCurrentOutputSlice(tag.wireBytes, 0, tag.wireBytes.size)
      return true
    }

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
        maxOutVideoPtsMs = maxOf(maxOutVideoPtsMs, mappedDts + tag.ctsMs.coerceIn(MIN_CLAMPED_CTS_MS, MAX_CLAMPED_CTS_MS))
        if (tag.isVideoKeyframe) {
          recordEmittedKeyframe(tag.keyframeFingerprint)
        }

        val spsPps = if (tag.isVideoKeyframe) pendingSpsPpsForFirstSplicedKeyframe else null
        pendingSpsPpsForFirstSplicedKeyframe = null

        val headerPrefixLen = tag.videoPayloadOffset
        val videoHeaderBytes = headerPrefixLen - 11
        if (
          spsPps != null &&
          spsPps.isNotEmpty() &&
          tag.dataSize > videoHeaderBytes &&
          !hasInbandParameterSet(tag.wireBytes, tag.dataSize, headerPrefixLen, stream0NalLengthSize, tag.videoCodecKind)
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
