package cattv.ui.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.ParserException
import androidx.media3.common.util.ParsableBitArray
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.NalUnitUtil
import androidx.media3.container.OpusUtil
import androidx.media3.extractor.AacUtil
import androidx.media3.extractor.Ac3Util
import androidx.media3.extractor.AvcConfig
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.HevcConfig
import androidx.media3.extractor.MpegAudioUtil
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import cattv.util.AppLog
import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * Extended HTTP-FLV [Extractor] for Media3 that seamlessly decodes:
 * 1. Standard FLV AVC (`codecId == 7`)
 * 2. China-standard HEVC-in-FLV (`codecId == 12`, both ISO HVCC and Huya Tencent-V265 raw Annex-B)
 * 3. Enhanced RTMP / FLV (`isExHeader == 1`, FourCC `hvc1`, `avc1`, and `av01` AV1)
 * 4. Accurate BT.709 + Limited Range SDR `ColorInfo` passthrough for HD streams whose SPS omits VUI color info
 * 5. AAC, MP3, G.711 A-law / mu-law audio tracks
 */
@OptIn(UnstableApi::class)
internal class HevcFlvExtractor : Extractor {

  companion object {
    val FACTORY: ExtractorsFactory = ExtractorsFactory { arrayOf(HevcFlvExtractor()) }

    private const val TAG = "CatTV-HevcFlv"

    private const val STATE_READING_FLV_HEADER = 1
    private const val STATE_SKIPPING_TO_TAG_HEADER = 2
    private const val STATE_READING_TAG_HEADER = 3
    private const val STATE_READING_TAG_DATA = 4

    private const val FLV_HEADER_SIZE = 9
    private const val MAX_FLV_HEADER_DATA_OFFSET = 4096
    private const val FLV_TAG_HEADER_SIZE = 11
    private const val MAX_TAG_BYTES = 8 * 1024 * 1024
    private const val FLV_MAGIC = 0x464C56 // "FLV"

    private const val TAG_TYPE_AUDIO = 8
    private const val TAG_TYPE_VIDEO = 9
    private const val TAG_TYPE_SCRIPT_DATA = 18

    private const val VIDEO_CODEC_AVC = 7
    private const val VIDEO_CODEC_HEVC = 12

    private const val FOURCC_AVC1 = 0x61766331 // "avc1"
    private const val FOURCC_HVC1 = 0x68766331 // "hvc1"
    private const val FOURCC_AV01 = 0x61763031 // "av01"

    private const val VIDEO_FRAME_KEYFRAME = 1
    private const val VIDEO_FRAME_COMMAND = 5

    private const val PACKET_TYPE_SEQUENCE_START = 0
    private const val PACKET_TYPE_CODED_FRAMES = 1
    private const val PACKET_TYPE_SEQUENCE_END = 2
    private const val PACKET_TYPE_CODED_FRAMES_X = 3

    private const val AUDIO_FORMAT_MP3 = 2
    private const val AUDIO_FORMAT_ALAW = 7
    private const val AUDIO_FORMAT_ULAW = 8
    private const val AUDIO_FORMAT_EX_HEADER = 9
    private const val AUDIO_FORMAT_AAC = 10
    private const val AAC_PACKET_TYPE_SEQUENCE_HEADER = 0
    private const val AAC_PACKET_TYPE_RAW = 1

    private const val FOURCC_MP4A = 0x6D703461 // "mp4a"
    private const val FOURCC_OPUS = 0x4F707573 // "Opus"
    private const val FOURCC_MP3 = 0x2E6D7033 // ".mp3"
    private const val FOURCC_AC3 = 0x61632D33 // "ac-3"
    private const val FOURCC_EC3 = 0x65632D33 // "ec-3"

    // Wait up to 45 media tags or 1.5s after the first track's format before finalizing single-track streams
    // when the other track was not advertised (or video arrived first).
    // When audio arrived first and FLV header advertises video (0x01), allow up to 4s / 220 tags so mid-GOP
    // joins on 2-4s keyframe intervals never prematurely lock the stream to audio-only.
    private const val SINGLE_TRACK_PROBE_MAX_TAGS = 45
    private const val SINGLE_TRACK_PROBE_MAX_DURATION_US = 1_500_000L
    private const val EXPECTED_VIDEO_PROBE_MAX_TAGS = 220
    private const val EXPECTED_VIDEO_PROBE_MAX_DURATION_US = 4_000_000L

    private const val TIMESTAMP_BACKWARDS_RESET_THRESHOLD_MS = 10_000L
    private const val INITIAL_EPOCH_JUMP_THRESHOLD_US = 10_000_000L

    private val AUDIO_SAMPLING_RATE_TABLE = intArrayOf(5512, 11025, 22050, 44100)
    private val AAC_SAMPLING_RATE_TABLE = intArrayOf(
      96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350,
    )
  }

  private val scratch = ParsableByteArray(4)
  private val headerBuffer = ParsableByteArray(FLV_HEADER_SIZE)
  private val tagHeaderBuffer = ParsableByteArray(FLV_TAG_HEADER_SIZE)
  private val tagData = ParsableByteArray()

  private val nalStartCode = ParsableByteArray(NalUnitUtil.NAL_START_CODE)
  private val nalLength = ParsableByteArray(4)
  private val mpegAudioHeader = MpegAudioUtil.Header()
  private val ac3BitArray = ParsableBitArray()

  private lateinit var extractorOutput: ExtractorOutput
  private var videoOutput: TrackOutput? = null
  private var audioOutput: TrackOutput? = null

  private var state = STATE_READING_FLV_HEADER
  private var hasLatchedTimestampOffset = false
  private var mediaTagTimestampOffsetUs = 0L
  private val timestampUnwrapper = FlvTimestampUnwrapper(
    backwardsResetThresholdMs = TIMESTAMP_BACKWARDS_RESET_THRESHOLD_MS,
    onLog = { msg -> AppLog.w(TAG, msg) },
  )
  private var lastEmittedMediaUs = 0L
  private var reanchoredVideoRawMs = Long.MIN_VALUE
  private var reanchoredVideoEpochOffsetMs = 0L

  private var bytesToNextTagHeader = 0
  private var tagType = 0
  private var tagDataSize = 0
  private var rawTagTimestampMs = 0L
  private var outputSeekMap = false
  private var tracksEnded = false
  private var headerFlags = 0
  private var mediaTagsSinceFirstFormat = 0
  private var firstFormatTimestampUs = C.TIME_UNSET

  // Video state
  private var videoNalLengthFieldLength = 4
  private var videoIsRawPassthrough = false // True for Annex-B HEVC (Huya) and raw OBU AV1
  private var hasOutputVideoFormat = false
  private var hasOutputVideoKeyframe = false
  private var lastVideoSeqHeaderBytes: ByteArray? = null
  private var lastVideoSeqCodecKey = 0

  // Audio state
  private var audioFormat = -1
  private var hasParsedAudioHeader = false
  private var hasOutputAudioFormat = false
  private var exAudioFourCc = 0
  private var lastAudioSeqHeaderBytes: ByteArray? = null
  private var lastAudioSeqCodecKey = 0

  override fun sniff(input: ExtractorInput): Boolean {
    scratch.reset(3)
    if (!input.peekFully(scratch.data, 0, 3, /* allowEndOfInput = */ true)) return false
    if (scratch.readUnsignedInt24() != FLV_MAGIC) return false

    if (!input.advancePeekPosition(2, /* allowEndOfInput = */ true)) return false // version + flags
    scratch.reset(4)
    if (!input.peekFully(scratch.data, 0, 4, /* allowEndOfInput = */ true)) return false
    val dataOffset = scratch.readInt()
    if (dataOffset < FLV_HEADER_SIZE || dataOffset > MAX_FLV_HEADER_DATA_OFFSET) return false

    input.resetPeekPosition()
    if (!input.advancePeekPosition(dataOffset, /* allowEndOfInput = */ true)) return false
    scratch.reset(4)
    if (!input.peekFully(scratch.data, 0, 4, /* allowEndOfInput = */ true)) return false
    return scratch.readInt() == 0
  }

  override fun init(output: ExtractorOutput) {
    extractorOutput = output
  }

  override fun seek(position: Long, timeUs: Long) {
    if (position == 0L) {
      state = STATE_READING_FLV_HEADER
      hasLatchedTimestampOffset = false
      mediaTagTimestampOffsetUs = 0L
      timestampUnwrapper.reset()
      lastEmittedMediaUs = 0L
      reanchoredVideoRawMs = Long.MIN_VALUE
      reanchoredVideoEpochOffsetMs = 0L
      mediaTagsSinceFirstFormat = 0
      firstFormatTimestampUs = C.TIME_UNSET
      videoNalLengthFieldLength = 4
      videoIsRawPassthrough = false
      hasOutputVideoFormat = false
      lastVideoSeqHeaderBytes = null
      lastVideoSeqCodecKey = 0
      audioFormat = -1
      hasParsedAudioHeader = false
      hasOutputAudioFormat = false
      exAudioFourCc = 0
      lastAudioSeqHeaderBytes = null
      lastAudioSeqCodecKey = 0
    } else {
      state = STATE_READING_TAG_HEADER
    }
    bytesToNextTagHeader = 0
    hasOutputVideoKeyframe = false
  }

  override fun release() {
    if (tagData.capacity() > 256 * 1024) {
      tagData.reset(ByteArray(0), 0)
    }
  }

  override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
    while (true) {
      when (state) {
        STATE_READING_FLV_HEADER -> {
          if (!readFlvHeader(input)) return Extractor.RESULT_END_OF_INPUT
        }
        STATE_SKIPPING_TO_TAG_HEADER -> {
          skipToTagHeader(input)
        }
        STATE_READING_TAG_HEADER -> {
          if (!readTagHeader(input)) return Extractor.RESULT_END_OF_INPUT
        }
        STATE_READING_TAG_DATA -> {
          if (readTagData(input)) return Extractor.RESULT_CONTINUE
        }
        else -> throw IllegalStateException("Invalid FLV extractor state: $state")
      }
    }
  }

  private fun readFlvHeader(input: ExtractorInput): Boolean {
    if (!input.readFully(headerBuffer.data, 0, FLV_HEADER_SIZE, /* allowEndOfInput = */ true)) {
      return false
    }
    headerBuffer.position = 0
    headerBuffer.skipBytes(4) // "FLV" + version
    headerFlags = headerBuffer.readUnsignedByte()
    // Do NOT trust the FLV header type flags (many Huya TX/AL/HS CDNs emit flags=0x01 video-only
    // even when full AAC audio tags follow!). Tracks are registered dynamically as sequence headers arrive,
    // and endTracks() is called as soon as both tracks are formatted (or after a short single-track probe).
    if ((headerFlags and 0x04) == 0) {
      AppLog.i(TAG, "FLV header omitted audio flag (flags=0x${headerFlags.toString(16)}); probing actual media tags")
    }

    val dataOffset = headerBuffer.readInt()
    if (dataOffset < FLV_HEADER_SIZE || dataOffset > MAX_FLV_HEADER_DATA_OFFSET) {
      throw ParserException.createForMalformedContainer("Invalid FLV header dataOffset: $dataOffset", null)
    }
    bytesToNextTagHeader = dataOffset - FLV_HEADER_SIZE + 4
    state = STATE_SKIPPING_TO_TAG_HEADER
    return true
  }

  private fun getOrCreateVideoOutput(): TrackOutput? {
    videoOutput?.let { return it }
    if (tracksEnded) return null
    return extractorOutput.track(TAG_TYPE_VIDEO, C.TRACK_TYPE_VIDEO).also { videoOutput = it }
  }

  private fun getOrCreateAudioOutput(): TrackOutput? {
    audioOutput?.let { return it }
    if (tracksEnded) return null
    return extractorOutput.track(TAG_TYPE_AUDIO, C.TRACK_TYPE_AUDIO).also { audioOutput = it }
  }

  private fun maybeEndTracks(timestampUs: Long, countedMediaTag: Boolean) {
    if (tracksEnded) return
    if (hasOutputVideoFormat && hasOutputAudioFormat) {
      extractorOutput.endTracks()
      tracksEnded = true
      return
    }
    if (hasOutputVideoFormat || hasOutputAudioFormat) {
      if (countedMediaTag) {
        mediaTagsSinceFirstFormat += 1
        if (firstFormatTimestampUs == C.TIME_UNSET) {
          firstFormatTimestampUs = timestampUs
        }
      }
      val elapsedUs = if (firstFormatTimestampUs != C.TIME_UNSET && timestampUs > firstFormatTimestampUs) {
        timestampUs - firstFormatTimestampUs
      } else {
        0L
      }
      val waitingForAdvertisedVideo =
        hasOutputAudioFormat && !hasOutputVideoFormat && (headerFlags and 0x01) != 0
      val maxTags = if (waitingForAdvertisedVideo) EXPECTED_VIDEO_PROBE_MAX_TAGS else SINGLE_TRACK_PROBE_MAX_TAGS
      val maxDurationUs = if (waitingForAdvertisedVideo) {
        EXPECTED_VIDEO_PROBE_MAX_DURATION_US
      } else {
        SINGLE_TRACK_PROBE_MAX_DURATION_US
      }
      if (mediaTagsSinceFirstFormat >= maxTags || elapsedUs >= maxDurationUs) {
        AppLog.i(
          TAG,
          "finalizing single-track FLV stream video=$hasOutputVideoFormat audio=$hasOutputAudioFormat tags=$mediaTagsSinceFirstFormat elapsedMs=${elapsedUs / 1000L} headerFlags=0x${headerFlags.toString(16)}",
        )
        extractorOutput.endTracks()
        tracksEnded = true
      }
    }
  }

  private fun skipToTagHeader(input: ExtractorInput) {
    if (bytesToNextTagHeader > 0) {
      input.skipFully(bytesToNextTagHeader)
      bytesToNextTagHeader = 0
    }
    state = STATE_READING_TAG_HEADER
  }

  private fun readTagHeader(input: ExtractorInput): Boolean {
    if (!input.readFully(tagHeaderBuffer.data, 0, FLV_TAG_HEADER_SIZE, /* allowEndOfInput = */ true)) {
      return false
    }
    tagHeaderBuffer.position = 0
    tagType = tagHeaderBuffer.readUnsignedByte() and 0x1F
    tagDataSize = tagHeaderBuffer.readUnsignedInt24()
    if (tagDataSize > MAX_TAG_BYTES) {
      throw ParserException.createForMalformedContainer("FLV tag size exceeds limit: $tagDataSize", null)
    }
    val tsLow24 = tagHeaderBuffer.readUnsignedInt24().toLong()
    val tsHigh8 = tagHeaderBuffer.readUnsignedByte().toLong()
    rawTagTimestampMs = (tsLow24 or (tsHigh8 shl 24)) and 0xFFFFFFFFL
    tagHeaderBuffer.skipBytes(3) // StreamID (always 0)
    state = STATE_READING_TAG_DATA
    return true
  }

  private fun readTagData(input: ExtractorInput): Boolean {
    var wasConsumed = true
    var wasSampleOutput = false

    when (tagType) {
      TAG_TYPE_AUDIO -> {
        if (tagDataSize > 0 && (!tracksEnded || audioOutput != null)) {
          ensureReadyForMediaOutput()
          val data = prepareTagData(input)
          wasSampleOutput = consumeAudioTag(data, rawTagTimestampMs)
          maybeEndTracks(lastEmittedMediaUs, countedMediaTag = wasSampleOutput)
        } else {
          input.skipFully(tagDataSize)
          wasConsumed = false
        }
      }

      TAG_TYPE_VIDEO -> {
        if (tagDataSize > 0 && (!tracksEnded || videoOutput != null)) {
          ensureReadyForMediaOutput()
          val data = prepareTagData(input)
          wasSampleOutput = consumeVideoTag(data, rawTagTimestampMs)
          maybeEndTracks(lastEmittedMediaUs, countedMediaTag = wasSampleOutput)
        } else {
          input.skipFully(tagDataSize)
          wasConsumed = false
        }
      }

      TAG_TYPE_SCRIPT_DATA -> {
        input.skipFully(tagDataSize)
        ensureReadyForMediaOutput()
        wasConsumed = false
      }

      else -> {
        input.skipFully(tagDataSize)
        wasConsumed = false
      }
    }

    bytesToNextTagHeader = 4 // PreviousTagSize
    state = STATE_SKIPPING_TO_TAG_HEADER
    return wasConsumed
  }

  private fun prepareTagData(input: ExtractorInput): ParsableByteArray {
    if (tagDataSize > tagData.capacity()) {
      val nextCap = minOf(maxOf(tagData.capacity() * 2, tagDataSize), MAX_TAG_BYTES)
      tagData.reset(ByteArray(nextCap), 0)
    } else {
      tagData.position = 0
    }
    tagData.setLimit(tagDataSize)
    input.readFully(tagData.data, 0, tagDataSize)
    return tagData
  }

  private fun ensureReadyForMediaOutput() {
    if (!outputSeekMap) {
      extractorOutput.seekMap(SeekMap.Unseekable(C.TIME_UNSET))
      outputSeekMap = true
    }
  }

  /**
   * Unwraps 32-bit unsigned FLV timestamps (handling both 49.7-day rollover and mid-stream encoder resets),
   * avoids latching the timeline epoch from a synthetic 0ms pre-video audio primer tag, and re-anchors on
   * large initial epoch jumps (>10s) when the first video keyframe arrives.
   */
  private fun resolveMediaTimestampUs(
    rawMs: Long,
    isVideo: Boolean,
    isFirstVideoKeyframe: Boolean = false,
  ): Long {
    if (!hasLatchedTimestampOffset && !isVideo && rawMs == 0L && !hasOutputVideoKeyframe) {
      return 0L
    }

    var unwrappedMs = timestampUnwrapper.unwrap(rawMs = rawMs, isVideo = isVideo)
    var unwrappedUs = unwrappedMs * 1_000L

    if (!hasLatchedTimestampOffset) {
      hasLatchedTimestampOffset = true
      mediaTagTimestampOffsetUs = if (unwrappedUs == 0L) 0L else -unwrappedUs
    } else if (isFirstVideoKeyframe) {
      val candidateUs = unwrappedUs + mediaTagTimestampOffsetUs
      if (candidateUs - lastEmittedMediaUs > INITIAL_EPOCH_JUMP_THRESHOLD_US) {
        val targetEmittedUs = lastEmittedMediaUs + 20_000L
        val desiredUnwrappedMs = ((targetEmittedUs - mediaTagTimestampOffsetUs) / 1_000L).coerceAtLeast(0L)
        AppLog.w(
          TAG,
          "re-anchoring FLV initial video epoch jump on first keyframe: jumpMs=${(candidateUs - lastEmittedMediaUs) / 1000L}",
        )
        // Re-anchor only the video track's raw epoch so audio (which started at 0ms) is never dragged negative.
        timestampUnwrapper.reanchorTrack(isVideo = true, rawMs = rawMs, desiredUnwrappedMs = desiredUnwrappedMs)
        reanchoredVideoRawMs = rawMs
        reanchoredVideoEpochOffsetMs = timestampUnwrapper.currentEpochOffsetMs(isVideo = true)
        unwrappedMs = desiredUnwrappedMs
        unwrappedUs = unwrappedMs * 1_000L
      }
    } else if (!isVideo && reanchoredVideoRawMs != Long.MIN_VALUE) {
      val candidateUs = unwrappedUs + mediaTagTimestampOffsetUs
      if (candidateUs - lastEmittedMediaUs > INITIAL_EPOCH_JUMP_THRESHOLD_US) {
        val videoEpochOffsetMs = timestampUnwrapper.currentEpochOffsetMs(isVideo = true)
        if (videoEpochOffsetMs == reanchoredVideoEpochOffsetMs) {
          val alignedUnwrappedMs = rawMs + videoEpochOffsetMs
          val alignedMappedUs = alignedUnwrappedMs * 1_000L + mediaTagTimestampOffsetUs
          val nearReanchoredVideoClock =
            kotlin.math.abs(rawMs - reanchoredVideoRawMs) <= 5_000L ||
              kotlin.math.abs(alignedMappedUs - lastEmittedMediaUs) <= 5_000_000L
          if (nearReanchoredVideoClock) {
            AppLog.w(
              TAG,
              "aligning primed FLV audio jump to re-anchored video clock: jumpMs=${(candidateUs - lastEmittedMediaUs) / 1000L}",
            )
            timestampUnwrapper.reanchorTrack(isVideo = false, rawMs = rawMs, desiredUnwrappedMs = alignedUnwrappedMs)
            reanchoredVideoRawMs = Long.MIN_VALUE
            unwrappedMs = alignedUnwrappedMs
            unwrappedUs = unwrappedMs * 1_000L
          }
        }
      }
    }

    val mappedUs = (unwrappedUs + mediaTagTimestampOffsetUs).coerceAtLeast(0L)
    if (mappedUs > lastEmittedMediaUs) {
      lastEmittedMediaUs = mappedUs
    }
    return mappedUs
  }

  /**
   * Passes through explicit SPS VUI [ColorInfo] (including bit depth) without fabricating synthetic
   * `COLOR_RANGE_LIMITED` / `COLOR_TRANSFER_SDR` tags when VUI is absent.
   * Fabricating Limited Range on unmarked or Full-Range OBS live streams causes double range expansion
   * (crushed blacks & clipped/overexposed whites) on MStar/MediaTek (`OMX.MS.*`) and Rockchip TVs.
   */
  private fun resolveColorInfo(
    parsedSpace: Int,
    parsedRange: Int,
    parsedTransfer: Int,
    lumaBitdepth: Int = Format.NO_VALUE,
    chromaBitdepth: Int = Format.NO_VALUE,
  ): ColorInfo? {
    val hasExplicit = parsedSpace != Format.NO_VALUE ||
      parsedTransfer != Format.NO_VALUE ||
      parsedRange != Format.NO_VALUE
    if (!hasExplicit) return null
    val builder = ColorInfo.Builder()
    if (parsedSpace != Format.NO_VALUE) builder.setColorSpace(parsedSpace)
    if (parsedRange != Format.NO_VALUE) builder.setColorRange(parsedRange)
    if (parsedTransfer != Format.NO_VALUE) builder.setColorTransfer(parsedTransfer)
    if (lumaBitdepth > 0) builder.setLumaBitdepth(lumaBitdepth)
    if (chromaBitdepth > 0) builder.setChromaBitdepth(chromaBitdepth)
    return builder.build()
  }

  private fun consumeVideoTag(data: ParsableByteArray, rawDtsMs: Long): Boolean {
    if (data.bytesLeft() < 2) return false
    val header = data.readUnsignedByte()
    val isExHeader = (header and 0x80) != 0
    val frameType = (header ushr 4) and 0x07
    if (frameType == VIDEO_FRAME_COMMAND) return false

    if (isExHeader) {
      val packetType = header and 0x0F
      if (data.bytesLeft() < 4) return false
      val fourCc = data.readInt()
      val isHevc = fourCc == FOURCC_HVC1
      val isAvc = fourCc == FOURCC_AVC1
      val isAv1 = fourCc == FOURCC_AV01
      if (!isHevc && !isAvc && !isAv1) return false

      return when (packetType) {
        PACKET_TYPE_SEQUENCE_START -> {
          if (isAv1) {
            parseAv1SequenceHeader(data = data)
          } else {
            parseVideoSequenceHeader(data = data, isHevc = isHevc)
          }
          false
        }
        PACKET_TYPE_CODED_FRAMES -> {
          val ctsMs = if (isAv1) {
            // Enhanced RTMP spec: AV1 CodedFrames carries no 3-byte CompositionTime field.
            0L
          } else {
            if (data.bytesLeft() < 3) return false
            readSignedInt24(data)
          }
          val out = videoOutput ?: return false
          emitVideoSample(
            data = data,
            rawDtsMs = rawDtsMs,
            ctsMs = ctsMs,
            isKeyframe = frameType == VIDEO_FRAME_KEYFRAME,
            output = out,
          )
        }
        PACKET_TYPE_CODED_FRAMES_X -> {
          val out = videoOutput ?: return false
          emitVideoSample(
            data = data,
            rawDtsMs = rawDtsMs,
            ctsMs = 0L,
            isKeyframe = frameType == VIDEO_FRAME_KEYFRAME,
            output = out,
          )
        }
        PACKET_TYPE_SEQUENCE_END -> false
        else -> false
      }
    } else {
      val codecId = header and 0x0F
      val isHevc = codecId == VIDEO_CODEC_HEVC
      val isAvc = codecId == VIDEO_CODEC_AVC
      if (!isHevc && !isAvc) return false

      val packetType = data.readUnsignedByte()
      if (data.bytesLeft() < 3) return false
      val ctsMs = readSignedInt24(data)

      return when (packetType) {
        PACKET_TYPE_SEQUENCE_START -> {
          parseVideoSequenceHeader(data = data, isHevc = isHevc)
          false
        }
        PACKET_TYPE_CODED_FRAMES -> {
          val out = videoOutput ?: return false
          emitVideoSample(
            data = data,
            rawDtsMs = rawDtsMs,
            ctsMs = ctsMs,
            isKeyframe = frameType == VIDEO_FRAME_KEYFRAME,
            output = out,
          )
        }
        PACKET_TYPE_SEQUENCE_END -> false
        else -> false
      }
    }
  }

  private fun parseAv1SequenceHeader(data: ParsableByteArray) {
    val len = data.bytesLeft()
    if (len < 4) return
    if (hasOutputVideoFormat && lastVideoSeqCodecKey == FOURCC_AV01 && byteSliceEquals(lastVideoSeqHeaderBytes, data.data, data.position, len)) {
      data.skipBytes(len)
      return
    }
    val configBytes = ByteArray(len)
    data.readBytes(configBytes, 0, len)
    val output = getOrCreateVideoOutput() ?: return
    val isUpdate = hasOutputVideoFormat
    videoIsRawPassthrough = true

    val formatBuilder = Format.Builder()
      .setSampleMimeType(MimeTypes.VIDEO_AV1)
      .setInitializationData(listOf(configBytes))
    // Derive standard `av01.P.LLT.DD` codec string from av1C 4-byte header if marker/version valid (0x81).
    if ((configBytes[0].toInt() and 0xFF) == 0x81) {
      val b1 = configBytes[1].toInt() and 0xFF
      val b2 = configBytes[2].toInt() and 0xFF
      val profile = (b1 ushr 5) and 0x07
      val level = b1 and 0x1F
      val tier = if ((b2 and 0x80) != 0) 'H' else 'M'
      val bitDepth = if ((b2 and 0x40) != 0) (if ((b2 and 0x20) != 0) 12 else 10) else 8
      val codecStr = String.format(Locale.US, "av01.%d.%02d%c.%02d", profile, level, tier, bitDepth)
      formatBuilder.setCodecs(codecStr)
    }
    output.format(formatBuilder.build())
    hasOutputVideoFormat = true
    lastVideoSeqCodecKey = FOURCC_AV01
    lastVideoSeqHeaderBytes = configBytes
    AppLog.i(TAG, "${if (isUpdate) "updated" else "configured"} Enhanced-FLV AV1 video track av1CLen=${configBytes.size}")
  }

  private fun parseVideoSequenceHeader(data: ParsableByteArray, isHevc: Boolean) {
    val len = data.bytesLeft()
    if (len < 5) return
    val codecKey = if (isHevc) VIDEO_CODEC_HEVC else VIDEO_CODEC_AVC
    if (hasOutputVideoFormat && lastVideoSeqCodecKey == codecKey && byteSliceEquals(lastVideoSeqHeaderBytes, data.data, data.position, len)) {
      data.skipBytes(len)
      return
    }
    val configBytes = ByteArray(len)
    data.readBytes(configBytes, 0, len)
    val isUpdate = hasOutputVideoFormat

    if (isHevc) {
      // Handle Huya `codec=265` (Tencent-V265) raw Annex-B sequence headers seamlessly.
      if (looksLikeAnnexB(configBytes, 0, configBytes.size)) {
        if (configureAnnexBHevcFormat(configBytes, isUpdate)) {
          lastVideoSeqCodecKey = codecKey
          lastVideoSeqHeaderBytes = configBytes
          return
        }
      }

      val configArray = ParsableByteArray(configBytes)
      val hevc = runCatching { HevcConfig.parse(configArray) }
        .onFailure { AppLog.w(TAG, "HevcConfig.parse failed: ${it.message}") }
        .getOrNull() ?: return
      val output = getOrCreateVideoOutput() ?: return
      videoIsRawPassthrough = false
      videoNalLengthFieldLength = hevc.nalUnitLengthFieldLength.coerceIn(1, 4)
      val formatBuilder = Format.Builder()
        .setSampleMimeType(MimeTypes.VIDEO_H265)
        .setCodecs(hevc.codecs)
        .setWidth(hevc.width)
        .setHeight(hevc.height)
        .setPixelWidthHeightRatio(hevc.pixelWidthHeightRatio)
        .setInitializationData(hevc.initializationData)
      resolveColorInfo(
        parsedSpace = hevc.colorSpace,
        parsedRange = hevc.colorRange,
        parsedTransfer = hevc.colorTransfer,
        lumaBitdepth = hevc.bitdepthLuma,
        chromaBitdepth = hevc.bitdepthChroma,
      )?.let { formatBuilder.setColorInfo(it) }
      output.format(formatBuilder.build())
      hasOutputVideoFormat = true
      lastVideoSeqCodecKey = codecKey
      lastVideoSeqHeaderBytes = configBytes
      AppLog.i(
        TAG,
        "${if (isUpdate) "updated" else "configured"} HVCC HEVC video track ${hevc.width}x${hevc.height} codecs=${hevc.codecs} bit=${hevc.bitdepthLuma} color=${hevc.colorSpace}/${hevc.colorRange}/${hevc.colorTransfer} nalLen=$videoNalLengthFieldLength",
      )
    } else {
      val configArray = ParsableByteArray(configBytes)
      val avc = runCatching { AvcConfig.parse(configArray) }
        .onFailure { AppLog.w(TAG, "AvcConfig.parse failed: ${it.message}") }
        .getOrNull() ?: return
      val output = getOrCreateVideoOutput() ?: return
      videoIsRawPassthrough = false
      videoNalLengthFieldLength = avc.nalUnitLengthFieldLength.coerceIn(1, 4)
      val formatBuilder = Format.Builder()
        .setSampleMimeType(MimeTypes.VIDEO_H264)
        .setCodecs(avc.codecs)
        .setWidth(avc.width)
        .setHeight(avc.height)
        .setPixelWidthHeightRatio(avc.pixelWidthHeightRatio)
        .setInitializationData(avc.initializationData)
      resolveColorInfo(
        parsedSpace = avc.colorSpace,
        parsedRange = avc.colorRange,
        parsedTransfer = avc.colorTransfer,
        lumaBitdepth = avc.bitdepthLuma,
        chromaBitdepth = avc.bitdepthChroma,
      )?.let { formatBuilder.setColorInfo(it) }
      output.format(formatBuilder.build())
      hasOutputVideoFormat = true
      lastVideoSeqCodecKey = codecKey
      lastVideoSeqHeaderBytes = configBytes
      if (isUpdate) {
        AppLog.i(TAG, "updated AVC video track ${avc.width}x${avc.height} codecs=${avc.codecs} nalLen=$videoNalLengthFieldLength")
      }
    }
  }

  private fun configureAnnexBHevcFormat(raw: ByteArray, isUpdate: Boolean): Boolean {
    val nalRanges = splitAnnexBNalRanges(raw)
    if (nalRanges.isEmpty()) return false

    var vpsRange: IntRange? = null
    var spsRange: IntRange? = null
    val csdOut = ByteArrayOutputStream(raw.size)

    for (range in nalRanges) {
      val start = range.first
      val end = range.last + 1
      if (end - start < 2) continue
      val nalType = (raw[start].toInt() ushr 1) and 0x3F
      if (nalType == NalUnitUtil.H265_NAL_UNIT_TYPE_VPS ||
        nalType == NalUnitUtil.H265_NAL_UNIT_TYPE_SPS ||
        nalType == NalUnitUtil.H265_NAL_UNIT_TYPE_PPS
      ) {
        csdOut.write(NalUnitUtil.NAL_START_CODE)
        csdOut.write(raw, start, end - start)
        if (nalType == NalUnitUtil.H265_NAL_UNIT_TYPE_VPS && vpsRange == null) vpsRange = range
        if (nalType == NalUnitUtil.H265_NAL_UNIT_TYPE_SPS && spsRange == null) spsRange = range
      }
    }

    val csd0 = csdOut.toByteArray()
    if (csd0.isEmpty()) return false

    val vpsData = vpsRange?.let { r ->
      runCatching { NalUnitUtil.parseH265VpsNalUnit(raw, r.first, r.last + 1) }.getOrNull()
    }
    val spsData = spsRange?.let { r ->
      runCatching { NalUnitUtil.parseH265SpsNalUnit(raw, r.first, r.last + 1, vpsData) }.getOrNull()
    }
    val initData = listOf(csd0)
    val codecs = runCatching { NalUnitUtil.getH265BaseLayerCodecsString(initData) }.getOrNull()

    val formatBuilder = Format.Builder()
      .setSampleMimeType(MimeTypes.VIDEO_H265)
      .setInitializationData(initData)
    if (!codecs.isNullOrBlank()) {
      formatBuilder.setCodecs(codecs)
    }
    if (spsData != null) {
      if (spsData.width > 0 && spsData.height > 0) {
        formatBuilder.setWidth(spsData.width).setHeight(spsData.height)
      }
      if (spsData.pixelWidthHeightRatio > 0f) {
        formatBuilder.setPixelWidthHeightRatio(spsData.pixelWidthHeightRatio)
      }
      resolveColorInfo(
        parsedSpace = spsData.colorSpace,
        parsedRange = spsData.colorRange,
        parsedTransfer = spsData.colorTransfer,
        lumaBitdepth = spsData.bitDepthLumaMinus8 + 8,
        chromaBitdepth = spsData.bitDepthChromaMinus8 + 8,
      )?.let { formatBuilder.setColorInfo(it) }
    }

    val output = getOrCreateVideoOutput() ?: return false
    videoIsRawPassthrough = true
    output.format(formatBuilder.build())
    hasOutputVideoFormat = true
    AppLog.i(
      TAG,
      "${if (isUpdate) "updated" else "configured"} Annex-B HEVC video track ${spsData?.width ?: 0}x${spsData?.height ?: 0} codecs=$codecs csdLen=${csd0.size}",
    )
    return true
  }

  private fun splitAnnexBNalRanges(buf: ByteArray): List<IntRange> {
    val starts = ArrayList<Pair<Int, Int>>(6)
    var i = 0
    while (i + 2 < buf.size) {
      if (buf[i].toInt() == 0 && buf[i + 1].toInt() == 0) {
        if (i + 3 < buf.size && buf[i + 2].toInt() == 0 && buf[i + 3].toInt() == 1) {
          starts.add(i to (i + 4))
          i += 4
          continue
        } else if (buf[i + 2].toInt() == 1) {
          starts.add(i to (i + 3))
          i += 3
          continue
        }
      }
      i += 1
    }
    if (starts.isEmpty()) return emptyList()
    val out = ArrayList<IntRange>(starts.size)
    for (idx in starts.indices) {
      val nalStart = starts[idx].second
      val nalEnd = if (idx + 1 < starts.size) starts[idx + 1].first else buf.size
      if (nalEnd > nalStart) {
        out.add(nalStart until nalEnd)
      }
    }
    return out
  }

  private fun emitVideoSample(
    data: ParsableByteArray,
    rawDtsMs: Long,
    ctsMs: Long,
    isKeyframe: Boolean,
    output: TrackOutput,
  ): Boolean {
    if (!hasOutputVideoFormat) return false
    if (!hasOutputVideoKeyframe && !isKeyframe) return false
    if (data.bytesLeft() <= 0) return false

    val dtsUs = resolveMediaTimestampUs(
      rawMs = rawDtsMs,
      isVideo = true,
      isFirstVideoKeyframe = !hasOutputVideoKeyframe && isKeyframe,
    )
    val ptsUs = (dtsUs + ctsMs * 1_000L).coerceAtLeast(0L)

    if (videoIsRawPassthrough) {
      val remaining = data.bytesLeft()
      output.sampleData(data, remaining)
      val bufferFlags = if (isKeyframe) C.BUFFER_FLAG_KEY_FRAME else 0
      output.sampleMetadata(ptsUs, bufferFlags, remaining, /* offset = */ 0, /* cryptoData = */ null)
      if (isKeyframe) {
        hasOutputVideoKeyframe = true
      }
      return true
    }

    val startPos = data.position
    val limit = data.limit()

    // Detect Annex-B framing upfront (before writing anything to TrackOutput) via a lightweight dry-run
    // so `00 00 00 01` is never misread as a 1-byte length-prefixed NAL unit.
    if (
      looksLikeAnnexB(data.data, startPos, limit) &&
      !isValidLengthPrefixedFrame(data.data, startPos, limit, videoNalLengthFieldLength)
    ) {
      val remaining = data.bytesLeft()
      if (remaining <= 0) return false
      output.sampleData(data, remaining)
      val bufferFlags = if (isKeyframe) C.BUFFER_FLAG_KEY_FRAME else 0
      output.sampleMetadata(ptsUs, bufferFlags, remaining, /* offset = */ 0, /* cryptoData = */ null)
      if (isKeyframe) {
        hasOutputVideoKeyframe = true
      }
      return true
    }

    val nalLengthData = nalLength.data
    nalLengthData[0] = 0
    nalLengthData[1] = 0
    nalLengthData[2] = 0
    val nalLengthBytesToFill = 4 - videoNalLengthFieldLength

    var bytesWritten = 0
    while (data.bytesLeft() >= videoNalLengthFieldLength) {
      data.readBytes(nalLengthData, nalLengthBytesToFill, videoNalLengthFieldLength)
      nalLength.position = 0
      val bytesToWrite = nalLength.readInt()
      if (bytesToWrite == 0) {
        // Skip zero-length filler NALs rather than truncating the rest of the video frame.
        continue
      }
      if (bytesToWrite < 0 || bytesToWrite > data.bytesLeft()) {
        break
      }
      nalStartCode.position = 0
      output.sampleData(nalStartCode, 4)
      bytesWritten += 4
      output.sampleData(data, bytesToWrite)
      bytesWritten += bytesToWrite
    }

    if (bytesWritten <= 0) return false
    val bufferFlags = if (isKeyframe) C.BUFFER_FLAG_KEY_FRAME else 0
    output.sampleMetadata(ptsUs, bufferFlags, bytesWritten, /* offset = */ 0, /* cryptoData = */ null)
    if (isKeyframe) {
      hasOutputVideoKeyframe = true
    }
    return true
  }

  private fun isValidLengthPrefixedFrame(
    buf: ByteArray,
    startPos: Int,
    limit: Int,
    nalLenFieldLength: Int,
  ): Boolean = isValidLengthPrefixedNalStream(buf, startPos, limit, nalLenFieldLength)

  private fun looksLikeAnnexB(buf: ByteArray, offset: Int, limit: Int): Boolean {
    if (limit - offset >= 4 &&
      buf[offset].toInt() == 0 &&
      buf[offset + 1].toInt() == 0 &&
      buf[offset + 2].toInt() == 0 &&
      buf[offset + 3].toInt() == 1
    ) {
      return true
    }
    if (limit - offset >= 3 &&
      buf[offset].toInt() == 0 &&
      buf[offset + 1].toInt() == 0 &&
      buf[offset + 2].toInt() == 1
    ) {
      return true
    }
    return false
  }

  private fun readSignedInt24(data: ParsableByteArray): Long {
    val raw = data.readUnsignedInt24()
    return if ((raw and 0x800000) != 0) (raw or -0x1000000).toLong() else raw.toLong()
  }

  private fun configureAacAudioFormat(
    configBytes: ByteArray,
    flvHeaderByte: Int,
    isEnhancedFlv: Boolean,
  ): Boolean {
    if (configBytes.size < 2) return false
    val codecKey = if (isEnhancedFlv) FOURCC_MP4A else AUDIO_FORMAT_AAC
    if (hasOutputAudioFormat && lastAudioSeqCodecKey == codecKey && lastAudioSeqHeaderBytes?.contentEquals(configBytes) == true) {
      return false
    }
    val output = getOrCreateAudioOutput() ?: return false
    val isUpdate = hasOutputAudioFormat
    val parsed = runCatching { AacUtil.parseAudioSpecificConfig(configBytes) }
      .onFailure { AppLog.w(TAG, "AacUtil.parseAudioSpecificConfig failed (len=${configBytes.size}), using fallback parser: ${it.message}") }
      .getOrNull()

    val format = if (parsed != null) {
      Format.Builder()
        .setSampleMimeType(MimeTypes.AUDIO_AAC)
        .setCodecs(parsed.codecs)
        .setChannelCount(parsed.channelCount)
        .setSampleRate(parsed.sampleRateHz)
        .setInitializationData(listOf(configBytes))
        .build()
    } else {
      val (fallbackRate, fallbackChannels) = parseAacConfigFallback(
        configBytes = configBytes,
        flvHeaderByte = flvHeaderByte,
        isEnhancedFlv = isEnhancedFlv,
      )
      Format.Builder()
        .setSampleMimeType(MimeTypes.AUDIO_AAC)
        .setChannelCount(fallbackChannels)
        .setSampleRate(fallbackRate)
        .setInitializationData(listOf(configBytes))
        .build()
    }
    output.format(format)
    hasOutputAudioFormat = true
    lastAudioSeqCodecKey = codecKey
    lastAudioSeqHeaderBytes = configBytes
    AppLog.i(
      TAG,
      "${if (isUpdate) "updated" else "configured"} FLV AAC audio track sr=${format.sampleRate} ch=${format.channelCount} codecs=${format.codecs} ex=$isEnhancedFlv",
    )
    return true
  }

  private fun parseAacConfigFallback(
    configBytes: ByteArray,
    flvHeaderByte: Int,
    isEnhancedFlv: Boolean,
  ): Pair<Int, Int> {
    val bits = ParsableBitArray(configBytes)
    var sampleRate = 0
    var channelCount = 0
    if (bits.bitsLeft() >= 5) {
      var aot = bits.readBits(5)
      if (aot == 31 && bits.bitsLeft() >= 6) {
        aot = 32 + bits.readBits(6)
      }
      if (bits.bitsLeft() >= 4) {
        val freqIdx = bits.readBits(4)
        sampleRate = if (freqIdx == 15) {
          if (bits.bitsLeft() >= 24) bits.readBits(24) else 0
        } else {
          AAC_SAMPLING_RATE_TABLE.getOrElse(freqIdx) { 0 }
        }
      }
      if (bits.bitsLeft() >= 4) {
        val chCfg = bits.readBits(4)
        channelCount = when {
          chCfg in 1..6 -> chCfg
          chCfg == 7 -> 8
          else -> 0
        }
      }
      // Explicit hierarchical SBR (AOT 5) / PS (AOT 29) carries extensionSamplingFrequency after channelConfiguration.
      if ((aot == 5 || aot == 29) && bits.bitsLeft() >= 4) {
        val extFreqIdx = bits.readBits(4)
        val extSampleRate = if (extFreqIdx == 15) {
          if (bits.bitsLeft() >= 24) bits.readBits(24) else 0
        } else {
          AAC_SAMPLING_RATE_TABLE.getOrElse(extFreqIdx) { 0 }
        }
        if (extSampleRate > 0) {
          sampleRate = extSampleRate
        }
        if (aot == 29 && channelCount == 1) {
          channelCount = 2
        }
      }
    }
    if (sampleRate <= 0) {
      sampleRate = if (isEnhancedFlv) 48_000 else AUDIO_SAMPLING_RATE_TABLE[(flvHeaderByte ushr 2) and 0x03]
    }
    if (channelCount <= 0) {
      channelCount = if (isEnhancedFlv) 2 else if ((flvHeaderByte and 0x01) != 0) 2 else 1
    }
    return sampleRate to channelCount
  }

  private fun configureMp3AudioFormatFromFrame(
    data: ParsableByteArray,
    fallbackHeaderByte: Int?,
    codecKey: Int,
  ): Boolean {
    val out = getOrCreateAudioOutput() ?: return false
    val savedPos = data.position
    var parsedMime = MimeTypes.AUDIO_MPEG
    var parsedSampleRate = Format.NO_VALUE
    var parsedChannels = Format.NO_VALUE
    if (data.bytesLeft() >= 4) {
      val syncHeader = data.readInt()
      data.position = savedPos
      if (mpegAudioHeader.setForHeaderData(syncHeader)) {
        parsedMime = mpegAudioHeader.mimeType ?: MimeTypes.AUDIO_MPEG
        parsedSampleRate = mpegAudioHeader.sampleRate
        parsedChannels = mpegAudioHeader.channels
      }
    }
    val builder = Format.Builder().setSampleMimeType(parsedMime)
    if (parsedSampleRate > 0) {
      builder.setSampleRate(parsedSampleRate)
    } else if (fallbackHeaderByte != null) {
      builder.setSampleRate(AUDIO_SAMPLING_RATE_TABLE[(fallbackHeaderByte ushr 2) and 0x03])
    }
    if (parsedChannels > 0) {
      builder.setChannelCount(parsedChannels)
    } else if (fallbackHeaderByte != null) {
      builder.setChannelCount(if ((fallbackHeaderByte and 0x01) != 0) 2 else 1)
    }
    val fmt = builder.build()
    out.format(fmt)
    hasOutputAudioFormat = true
    lastAudioSeqCodecKey = codecKey
    lastAudioSeqHeaderBytes = null
    return true
  }

  private fun configureAc3OrEc3FormatFromFrame(
    data: ParsableByteArray,
    fourCc: Int,
  ): Boolean {
    val out = getOrCreateAudioOutput() ?: return false
    val defaultMime = if (fourCc == FOURCC_AC3) MimeTypes.AUDIO_AC3 else MimeTypes.AUDIO_E_AC3
    val builder = Format.Builder().setSampleMimeType(defaultMime)
    if (data.bytesLeft() >= 16) {
      val savedPos = data.position
      ac3BitArray.reset(data.data, data.limit())
      ac3BitArray.setPosition(savedPos * 8)
      val syncInfo = runCatching { Ac3Util.parseAc3SyncframeInfo(ac3BitArray) }.getOrNull()
      if (syncInfo != null && syncInfo.sampleRate > 0 && syncInfo.channelCount > 0) {
        if (!syncInfo.mimeType.isNullOrBlank()) {
          builder.setSampleMimeType(syncInfo.mimeType)
        }
        builder.setSampleRate(syncInfo.sampleRate)
        builder.setChannelCount(syncInfo.channelCount)
      }
    }
    out.format(builder.build())
    hasOutputAudioFormat = true
    lastAudioSeqCodecKey = fourCc
    lastAudioSeqHeaderBytes = null
    return true
  }

  private fun consumeAudioTag(data: ParsableByteArray, rawTsMs: Long): Boolean {
    if (data.bytesLeft() < 1) return false
    val header = data.readUnsignedByte()
    val tagSoundFormat = (header ushr 4) and 0x0F

    if (tagSoundFormat == AUDIO_FORMAT_EX_HEADER) {
      // Enhanced RTMP / FLV Audio (`soundFormat == 9`, packetType in low 4 bits, followed by 4-byte FourCC).
      val packetType = header and 0x0F
      if (data.bytesLeft() < 4) return false
      val fourCc = data.readInt()
      if (packetType == PACKET_TYPE_SEQUENCE_START) {
        val cfgBytes = ByteArray(data.bytesLeft())
        if (cfgBytes.isNotEmpty()) data.readBytes(cfgBytes, 0, cfgBytes.size)
        when (fourCc) {
          FOURCC_MP4A -> {
            exAudioFourCc = fourCc
            audioFormat = AUDIO_FORMAT_EX_HEADER
            hasParsedAudioHeader = true
            configureAacAudioFormat(cfgBytes, header, isEnhancedFlv = true)
          }
          FOURCC_OPUS -> {
            exAudioFourCc = fourCc
            audioFormat = AUDIO_FORMAT_EX_HEADER
            hasParsedAudioHeader = true
            if (hasOutputAudioFormat && lastAudioSeqCodecKey == FOURCC_OPUS && lastAudioSeqHeaderBytes?.contentEquals(cfgBytes) == true) {
              return false
            }
            val out = getOrCreateAudioOutput() ?: return false
            val isUpdate = hasOutputAudioFormat
            val channels = if (cfgBytes.size >= 10) {
              OpusUtil.getChannelCount(cfgBytes).coerceIn(1, 8)
            } else {
              2
            }
            val initData = if (cfgBytes.size >= 12) {
              OpusUtil.buildInitializationData(cfgBytes)
            } else if (cfgBytes.isNotEmpty()) {
              listOf(cfgBytes)
            } else {
              emptyList()
            }
            val fmt = Format.Builder()
              .setSampleMimeType(MimeTypes.AUDIO_OPUS)
              .setChannelCount(channels)
              .setSampleRate(OpusUtil.SAMPLE_RATE)
              .setInitializationData(initData)
              .build()
            out.format(fmt)
            hasOutputAudioFormat = true
            lastAudioSeqCodecKey = FOURCC_OPUS
            lastAudioSeqHeaderBytes = cfgBytes
            AppLog.i(TAG, "${if (isUpdate) "updated" else "configured"} Enhanced-FLV Opus audio track sr=${OpusUtil.SAMPLE_RATE} ch=$channels cfgLen=${cfgBytes.size}")
          }
          FOURCC_MP3, FOURCC_AC3, FOURCC_EC3 -> {
            exAudioFourCc = fourCc
            audioFormat = AUDIO_FORMAT_EX_HEADER
            hasParsedAudioHeader = true
            // Defer format configuration until the first coded frame so real sample rate & channel count
            // can be parsed from the bitstream sync header rather than hardcoded.
            if (hasOutputAudioFormat && lastAudioSeqCodecKey != fourCc) {
              hasOutputAudioFormat = false
            }
          }
        }
        return false
      } else if (packetType == PACKET_TYPE_CODED_FRAMES) {
        if (exAudioFourCc != 0 && fourCc != exAudioFourCc) {
          return false
        }
        if (!hasOutputAudioFormat || lastAudioSeqCodecKey != fourCc) {
          when (fourCc) {
            FOURCC_MP3 -> {
              exAudioFourCc = fourCc
              audioFormat = AUDIO_FORMAT_EX_HEADER
              hasParsedAudioHeader = true
              if (!configureMp3AudioFormatFromFrame(data, fallbackHeaderByte = null, codecKey = FOURCC_MP3)) {
                return false
              }
            }
            FOURCC_AC3, FOURCC_EC3 -> {
              exAudioFourCc = fourCc
              audioFormat = AUDIO_FORMAT_EX_HEADER
              hasParsedAudioHeader = true
              if (!configureAc3OrEc3FormatFromFrame(data, fourCc)) {
                return false
              }
            }
            else -> return false
          }
        }
        val out = audioOutput ?: return false
        val sampleSize = data.bytesLeft()
        if (sampleSize <= 0) return false
        val timestampUs = resolveMediaTimestampUs(rawMs = rawTsMs, isVideo = false)
        out.sampleData(data, sampleSize)
        out.sampleMetadata(timestampUs, C.BUFFER_FLAG_KEY_FRAME, sampleSize, 0, null)
        return true
      }
      return false
    }

    if (!hasParsedAudioHeader || (tagSoundFormat != audioFormat && (tagSoundFormat == AUDIO_FORMAT_MP3 || tagSoundFormat == AUDIO_FORMAT_AAC || tagSoundFormat == AUDIO_FORMAT_ALAW || tagSoundFormat == AUDIO_FORMAT_ULAW))) {
      audioFormat = tagSoundFormat
      exAudioFourCc = 0
      when (audioFormat) {
        AUDIO_FORMAT_MP3 -> {
          if (!configureMp3AudioFormatFromFrame(data, fallbackHeaderByte = header, codecKey = AUDIO_FORMAT_MP3)) {
            return false
          }
          hasParsedAudioHeader = true
        }
        AUDIO_FORMAT_ALAW, AUDIO_FORMAT_ULAW -> {
          val out = getOrCreateAudioOutput() ?: return false
          val mime = if (audioFormat == AUDIO_FORMAT_ALAW) MimeTypes.AUDIO_ALAW else MimeTypes.AUDIO_MLAW
          val format = Format.Builder()
            .setSampleMimeType(mime)
            .setChannelCount(1)
            .setSampleRate(8000)
            .build()
          out.format(format)
          hasOutputAudioFormat = true
          hasParsedAudioHeader = true
          lastAudioSeqCodecKey = audioFormat
          lastAudioSeqHeaderBytes = null
        }
        AUDIO_FORMAT_AAC -> {
          if (hasOutputAudioFormat && lastAudioSeqCodecKey != AUDIO_FORMAT_AAC) {
            hasOutputAudioFormat = false
          }
          hasParsedAudioHeader = true
        }
        else -> return false
      }
    }

    if (audioFormat == AUDIO_FORMAT_MP3 || audioFormat == AUDIO_FORMAT_ALAW || audioFormat == AUDIO_FORMAT_ULAW) {
      val out = audioOutput ?: return false
      val sampleSize = data.bytesLeft()
      if (sampleSize <= 0) return false
      val timestampUs = resolveMediaTimestampUs(rawMs = rawTsMs, isVideo = false)
      out.sampleData(data, sampleSize)
      out.sampleMetadata(timestampUs, C.BUFFER_FLAG_KEY_FRAME, sampleSize, 0, null)
      return true
    }

    if (audioFormat == AUDIO_FORMAT_AAC) {
      if (data.bytesLeft() < 1) return false
      val packetType = data.readUnsignedByte()
      if (packetType == AAC_PACKET_TYPE_SEQUENCE_HEADER) {
        val len = data.bytesLeft()
        if (hasOutputAudioFormat && lastAudioSeqCodecKey == AUDIO_FORMAT_AAC && byteSliceEquals(lastAudioSeqHeaderBytes, data.data, data.position, len)) {
          data.skipBytes(len)
          return false
        }
        val configBytes = ByteArray(len)
        data.readBytes(configBytes, 0, len)
        configureAacAudioFormat(configBytes, header, isEnhancedFlv = false)
        return false
      } else if (packetType == AAC_PACKET_TYPE_RAW && hasOutputAudioFormat && lastAudioSeqCodecKey == AUDIO_FORMAT_AAC) {
        val out = audioOutput ?: return false
        val sampleSize = data.bytesLeft()
        if (sampleSize <= 0) return false
        val timestampUs = resolveMediaTimestampUs(rawMs = rawTsMs, isVideo = false)
        out.sampleData(data, sampleSize)
        out.sampleMetadata(timestampUs, C.BUFFER_FLAG_KEY_FRAME, sampleSize, 0, null)
        return true
      }
    }
    return false
  }
}
