package cattv.ui.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.NalUnitUtil
import androidx.media3.extractor.AacUtil
import androidx.media3.extractor.AvcConfig
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.HevcConfig
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import cattv.util.AppLog
import java.io.ByteArrayOutputStream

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
    private const val FLV_TAG_HEADER_SIZE = 11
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
    private const val AUDIO_FORMAT_AAC = 10
    private const val AAC_PACKET_TYPE_SEQUENCE_HEADER = 0
    private const val AAC_PACKET_TYPE_RAW = 1

    private val AUDIO_SAMPLING_RATE_TABLE = intArrayOf(5512, 11025, 22050, 44100)
  }

  private val scratch = ParsableByteArray(4)
  private val headerBuffer = ParsableByteArray(FLV_HEADER_SIZE)
  private val tagHeaderBuffer = ParsableByteArray(FLV_TAG_HEADER_SIZE)
  private val tagData = ParsableByteArray()

  private val nalStartCode = ParsableByteArray(NalUnitUtil.NAL_START_CODE)
  private val nalLength = ParsableByteArray(4)

  private lateinit var extractorOutput: ExtractorOutput
  private var videoOutput: TrackOutput? = null
  private var audioOutput: TrackOutput? = null

  private var state = STATE_READING_FLV_HEADER
  private var outputFirstSample = false
  private var mediaTagTimestampOffsetUs = 0L
  private var bytesToNextTagHeader = 0
  private var tagType = 0
  private var tagDataSize = 0
  private var tagTimestampUs = 0L
  private var outputSeekMap = false

  // Video state
  private var videoNalLengthFieldLength = 4
  private var videoIsRawPassthrough = false // True for Annex-B HEVC (Huya) and raw OBU AV1
  private var hasOutputVideoFormat = false
  private var hasOutputVideoKeyframe = false

  // Audio state
  private var audioFormat = -1
  private var hasParsedAudioHeader = false
  private var hasOutputAudioFormat = false

  override fun sniff(input: ExtractorInput): Boolean {
    scratch.reset(3)
    input.peekFully(scratch.data, 0, 3)
    if (scratch.readUnsignedInt24() != FLV_MAGIC) return false

    input.advancePeekPosition(2) // version + flags
    scratch.reset(4)
    input.peekFully(scratch.data, 0, 4)
    val dataOffset = scratch.readInt()
    if (dataOffset < FLV_HEADER_SIZE || dataOffset > 4096) return false

    input.resetPeekPosition()
    input.advancePeekPosition(dataOffset)
    scratch.reset(4)
    input.peekFully(scratch.data, 0, 4)
    return scratch.readInt() == 0
  }

  override fun init(output: ExtractorOutput) {
    extractorOutput = output
  }

  override fun seek(position: Long, timeUs: Long) {
    if (position == 0L) {
      state = STATE_READING_FLV_HEADER
      outputFirstSample = false
    } else {
      state = STATE_READING_TAG_HEADER
    }
    bytesToNextTagHeader = 0
    hasOutputVideoKeyframe = false
  }

  override fun release() = Unit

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
    val flags = headerBuffer.readUnsignedByte()
    val hasAudio = (flags and 0x04) != 0
    val hasVideo = (flags and 0x01) != 0
    if (hasAudio && audioOutput == null) {
      audioOutput = extractorOutput.track(TAG_TYPE_AUDIO, C.TRACK_TYPE_AUDIO)
    }
    if (hasVideo && videoOutput == null) {
      videoOutput = extractorOutput.track(TAG_TYPE_VIDEO, C.TRACK_TYPE_VIDEO)
    }
    if (videoOutput == null && audioOutput == null) {
      videoOutput = extractorOutput.track(TAG_TYPE_VIDEO, C.TRACK_TYPE_VIDEO)
      audioOutput = extractorOutput.track(TAG_TYPE_AUDIO, C.TRACK_TYPE_AUDIO)
    }
    extractorOutput.endTracks()

    val dataOffset = headerBuffer.readInt()
    bytesToNextTagHeader = (dataOffset - FLV_HEADER_SIZE + 4).coerceAtLeast(4)
    state = STATE_SKIPPING_TO_TAG_HEADER
    return true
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
    val tsLow24 = tagHeaderBuffer.readUnsignedInt24().toLong()
    val tsHigh8 = tagHeaderBuffer.readUnsignedByte().toLong()
    val tsMs = tsLow24 or (tsHigh8 shl 24)
    tagTimestampUs = tsMs * 1_000L
    tagHeaderBuffer.skipBytes(3) // StreamID (always 0)
    state = STATE_READING_TAG_DATA
    return true
  }

  private fun readTagData(input: ExtractorInput): Boolean {
    var wasConsumed = true
    var wasSampleOutput = false
    val timestampUs = getCurrentTimestampUs()

    when (tagType) {
      TAG_TYPE_AUDIO -> {
        val out = audioOutput
        if (out != null && tagDataSize > 0) {
          ensureReadyForMediaOutput()
          val data = prepareTagData(input)
          wasSampleOutput = consumeAudioTag(data, timestampUs, out)
        } else {
          input.skipFully(tagDataSize)
          wasConsumed = false
        }
      }

      TAG_TYPE_VIDEO -> {
        val out = videoOutput
        if (out != null && tagDataSize > 0) {
          ensureReadyForMediaOutput()
          val data = prepareTagData(input)
          wasSampleOutput = consumeVideoTag(data, timestampUs, out)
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

    if (!outputFirstSample && wasSampleOutput) {
      outputFirstSample = true
      mediaTagTimestampOffsetUs = if (tagTimestampUs == 0L) 0L else -tagTimestampUs
    }
    bytesToNextTagHeader = 4 // PreviousTagSize
    state = STATE_SKIPPING_TO_TAG_HEADER
    return wasConsumed
  }

  private fun prepareTagData(input: ExtractorInput): ParsableByteArray {
    if (tagDataSize > tagData.capacity()) {
      tagData.reset(ByteArray(maxOf(tagData.capacity() * 2, tagDataSize)), 0)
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

  private fun getCurrentTimestampUs(): Long {
    return if (outputFirstSample) {
      tagTimestampUs + mediaTagTimestampOffsetUs
    } else {
      0L
    }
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

  private fun consumeVideoTag(data: ParsableByteArray, dtsUs: Long, output: TrackOutput): Boolean {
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
            parseAv1SequenceHeader(data = data, output = output)
          } else {
            parseVideoSequenceHeader(data = data, isHevc = isHevc, output = output)
          }
          false
        }
        PACKET_TYPE_CODED_FRAMES -> {
          val ptsUs = if (isAv1) {
            // Enhanced RTMP spec: AV1 CodedFrames carries no 3-byte CompositionTime field.
            dtsUs
          } else {
            if (data.bytesLeft() < 3) return false
            dtsUs + readSignedInt24(data) * 1_000L
          }
          emitVideoSample(
            data = data,
            ptsUs = ptsUs,
            isKeyframe = frameType == VIDEO_FRAME_KEYFRAME,
            output = output,
          )
        }
        PACKET_TYPE_CODED_FRAMES_X -> {
          emitVideoSample(
            data = data,
            ptsUs = dtsUs,
            isKeyframe = frameType == VIDEO_FRAME_KEYFRAME,
            output = output,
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
          parseVideoSequenceHeader(data = data, isHevc = isHevc, output = output)
          false
        }
        PACKET_TYPE_CODED_FRAMES -> {
          emitVideoSample(
            data = data,
            ptsUs = dtsUs + ctsMs * 1_000L,
            isKeyframe = frameType == VIDEO_FRAME_KEYFRAME,
            output = output,
          )
        }
        PACKET_TYPE_SEQUENCE_END -> false
        else -> false
      }
    }
  }

  private fun parseAv1SequenceHeader(data: ParsableByteArray, output: TrackOutput) {
    if (hasOutputVideoFormat || data.bytesLeft() < 4) return
    val configBytes = ByteArray(data.bytesLeft())
    data.readBytes(configBytes, 0, configBytes.size)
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
      val codecStr = String.format("av01.%d.%02d%c.%02d", profile, level, tier, bitDepth)
      formatBuilder.setCodecs(codecStr)
    }
    output.format(formatBuilder.build())
    hasOutputVideoFormat = true
    AppLog.i(TAG, "configured Enhanced-FLV AV1 video track av1CLen=${configBytes.size}")
  }

  private fun parseVideoSequenceHeader(data: ParsableByteArray, isHevc: Boolean, output: TrackOutput) {
    if (hasOutputVideoFormat || data.bytesLeft() < 5) return
    val configBytes = ByteArray(data.bytesLeft())
    data.readBytes(configBytes, 0, configBytes.size)

    if (isHevc) {
      // Handle Huya `codec=265` (Tencent-V265) raw Annex-B sequence headers seamlessly.
      if (looksLikeAnnexB(configBytes, 0, configBytes.size)) {
        if (configureAnnexBHevcFormat(configBytes, output)) {
          return
        }
      }

      val configArray = ParsableByteArray(configBytes)
      val hevc = runCatching { HevcConfig.parse(configArray) }
        .onFailure { AppLog.w(TAG, "HevcConfig.parse failed: ${it.message}") }
        .getOrNull() ?: return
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
      AppLog.i(
        TAG,
        "configured HVCC HEVC video track ${hevc.width}x${hevc.height} codecs=${hevc.codecs} bit=${hevc.bitdepthLuma} color=${hevc.colorSpace}/${hevc.colorRange}/${hevc.colorTransfer} nalLen=$videoNalLengthFieldLength",
      )
    } else {
      val configArray = ParsableByteArray(configBytes)
      val avc = runCatching { AvcConfig.parse(configArray) }
        .onFailure { AppLog.w(TAG, "AvcConfig.parse failed: ${it.message}") }
        .getOrNull() ?: return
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
    }
  }

  private fun configureAnnexBHevcFormat(raw: ByteArray, output: TrackOutput): Boolean {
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

    videoIsRawPassthrough = true
    output.format(formatBuilder.build())
    hasOutputVideoFormat = true
    AppLog.i(
      TAG,
      "configured Annex-B HEVC video track ${spsData?.width ?: 0}x${spsData?.height ?: 0} codecs=$codecs csdLen=${csd0.size}",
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
    ptsUs: Long,
    isKeyframe: Boolean,
    output: TrackOutput,
  ): Boolean {
    if (!hasOutputVideoFormat) return false
    if (!hasOutputVideoKeyframe && !isKeyframe) return false
    if (data.bytesLeft() <= 0) return false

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
    val nalLengthData = nalLength.data
    nalLengthData[0] = 0
    nalLengthData[1] = 0
    nalLengthData[2] = 0
    val nalLengthBytesToFill = 4 - videoNalLengthFieldLength

    var bytesWritten = 0
    var fallbackAnnexB = false

    while (data.bytesLeft() >= videoNalLengthFieldLength) {
      data.readBytes(nalLengthData, nalLengthBytesToFill, videoNalLengthFieldLength)
      nalLength.position = 0
      val bytesToWrite = nalLength.readUnsignedIntToInt()
      if (bytesToWrite <= 0 || bytesToWrite > data.bytesLeft()) {
        if (bytesWritten == 0 && looksLikeAnnexB(data.data, startPos, data.limit())) {
          fallbackAnnexB = true
        }
        break
      }
      nalStartCode.position = 0
      output.sampleData(nalStartCode, 4)
      bytesWritten += 4
      output.sampleData(data, bytesToWrite)
      bytesWritten += bytesToWrite
    }

    if (fallbackAnnexB) {
      data.position = startPos
      val remaining = data.bytesLeft()
      if (remaining > 0) {
        output.sampleData(data, remaining)
        bytesWritten = remaining
      }
    }

    if (bytesWritten <= 0) return false
    val bufferFlags = if (isKeyframe) C.BUFFER_FLAG_KEY_FRAME else 0
    output.sampleMetadata(ptsUs, bufferFlags, bytesWritten, /* offset = */ 0, /* cryptoData = */ null)
    if (isKeyframe) {
      hasOutputVideoKeyframe = true
    }
    return true
  }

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

  private fun consumeAudioTag(data: ParsableByteArray, timestampUs: Long, output: TrackOutput): Boolean {
    if (data.bytesLeft() < 1) return false
    val header = data.readUnsignedByte()
    if (!hasParsedAudioHeader) {
      audioFormat = (header ushr 4) and 0x0F
      when (audioFormat) {
        AUDIO_FORMAT_MP3 -> {
          val sampleRate = AUDIO_SAMPLING_RATE_TABLE[(header ushr 2) and 0x03]
          val format = Format.Builder()
            .setSampleMimeType(MimeTypes.AUDIO_MPEG)
            .setChannelCount(1)
            .setSampleRate(sampleRate)
            .build()
          output.format(format)
          hasOutputAudioFormat = true
        }
        AUDIO_FORMAT_ALAW, AUDIO_FORMAT_ULAW -> {
          val mime = if (audioFormat == AUDIO_FORMAT_ALAW) MimeTypes.AUDIO_ALAW else MimeTypes.AUDIO_MLAW
          val format = Format.Builder()
            .setSampleMimeType(mime)
            .setChannelCount(1)
            .setSampleRate(8000)
            .build()
          output.format(format)
          hasOutputAudioFormat = true
        }
        AUDIO_FORMAT_AAC -> Unit
        else -> return false
      }
      hasParsedAudioHeader = true
    }

    if (audioFormat == AUDIO_FORMAT_MP3 || audioFormat == AUDIO_FORMAT_ALAW || audioFormat == AUDIO_FORMAT_ULAW) {
      val sampleSize = data.bytesLeft()
      if (sampleSize <= 0) return false
      output.sampleData(data, sampleSize)
      output.sampleMetadata(timestampUs, C.BUFFER_FLAG_KEY_FRAME, sampleSize, 0, null)
      return true
    }

    if (audioFormat == AUDIO_FORMAT_AAC) {
      if (data.bytesLeft() < 1) return false
      val packetType = data.readUnsignedByte()
      if (packetType == AAC_PACKET_TYPE_SEQUENCE_HEADER && !hasOutputAudioFormat) {
        val configBytes = ByteArray(data.bytesLeft())
        data.readBytes(configBytes, 0, configBytes.size)
        val aacConfig = runCatching { AacUtil.parseAudioSpecificConfig(configBytes) }.getOrNull() ?: return false
        val format = Format.Builder()
          .setSampleMimeType(MimeTypes.AUDIO_AAC)
          .setCodecs(aacConfig.codecs)
          .setChannelCount(aacConfig.channelCount)
          .setSampleRate(aacConfig.sampleRateHz)
          .setInitializationData(listOf(configBytes))
          .build()
        output.format(format)
        hasOutputAudioFormat = true
        return false
      } else if (packetType == AAC_PACKET_TYPE_RAW && hasOutputAudioFormat) {
        val sampleSize = data.bytesLeft()
        if (sampleSize <= 0) return false
        output.sampleData(data, sampleSize)
        output.sampleMetadata(timestampUs, C.BUFFER_FLAG_KEY_FRAME, sampleSize, 0, null)
        return true
      }
    }
    return false
  }
}
