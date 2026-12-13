package cattv.ui.player

import android.content.Context
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.view.TextureView
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.PlaybackVideoGraphWrapper
import androidx.media3.exoplayer.video.VideoFrameReleaseControl
import androidx.media3.exoplayer.video.VideoRendererEventListener
import cattv.ui.system.DeviceMediaCapabilities
import cattv.util.AppLog

/**
 * Cross-device MediaCodec selector:
 * - Normal mode: deprioritizes vendor Dolby Vision decoders (e.g. `OMX.MS.AVC.DOLBY_VISION.Decoder`,
 *   `OMX.MS.AV1.DOLBY_VISION.Decoder` on TCL/FFALCON/Hisense/Sony MTK TVs) for regular SDR live streams.
 * - Software-safe mode (`preferSoftwareVideo = true`): prioritizes system software video decoders
 *   (`c2.android.*` / `OMX.google.*`) to rescue boxes whose vendor OMX decoders produce green/black screens.
 */
@OptIn(UnstableApi::class)
internal class CatTvMediaCodecSelector(
  private val preferSoftwareVideo: Boolean,
) : MediaCodecSelector {
  override fun getDecoderInfos(
    mimeType: String,
    requiresSecureDecoder: Boolean,
    requiresTunnelingDecoder: Boolean,
  ): MutableList<MediaCodecInfo> {
    val raw = MediaCodecSelector.DEFAULT.getDecoderInfos(
      mimeType,
      requiresSecureDecoder,
      requiresTunnelingDecoder,
    )
    if (raw.size <= 1) return raw

    if (preferSoftwareVideo && mimeType.startsWith("video/", ignoreCase = true)) {
      val (sw, hw) = raw.partition { DeviceMediaCapabilities.isSoftwareCodecName(it.name) || it.softwareOnly }
      if (sw.isNotEmpty()) {
        return ArrayList<MediaCodecInfo>(raw.size).apply {
          addAll(sw)
          addAll(hw)
        }
      }
      return raw
    }

    if (mimeType.equals(MimeTypes.VIDEO_DOLBY_VISION, ignoreCase = true)) {
      return raw
    }
    val (nonDovi, dovi) = raw.partition { !DeviceMediaCapabilities.isDolbyVisionCodecName(it.name) }
    if (dovi.isEmpty()) return raw
    return ArrayList<MediaCodecInfo>(raw.size).apply {
      addAll(nonDovi)
      addAll(dovi)
    }
  }
}

/**
 * Cross-device MediaCodec video renderer with color-pipeline protection:
 * - On MStar/MTK legacy OMX decoders (`OMX.MS.*`), strips redundant SDR `KEY_COLOR_*` overrides so the TV's
 *   OMX HAL does not double-stretch Limited Range (`[16..235] -> [0..255]`) and clip highlights.
 * - In Color-Safe mode with GPU enhancement active, enables Media3 OpenGL HDR-to-SDR tone mapping on
 *   [PlaybackVideoGraphWrapper] so BT.2020 PQ/HLG streams are tone-mapped to calibrated BT.709 SDR
 *   (including on Android 8-11 where decoder tone-mapping is unavailable) instead of feeding raw PQ
 *   into an sRGB `TextureView`.
 * - In Color-Safe mode without GL effects on Android 12+ (API 31+), requests native hardware HDR-to-SDR
 *   tone mapping (`KEY_COLOR_TRANSFER_REQUEST = COLOR_TRANSFER_SDR_VIDEO`).
 */
@OptIn(UnstableApi::class)
internal class CatTvVideoRenderer(
  context: Context,
  codecAdapterFactory: MediaCodecAdapter.Factory,
  mediaCodecSelector: MediaCodecSelector,
  allowedJoiningTimeMs: Long,
  enableDecoderFallback: Boolean,
  eventHandler: Handler?,
  eventListener: VideoRendererEventListener?,
  maxDroppedFramesToNotify: Int,
  private val colorSafeActive: Boolean,
  private val sharpenPipelineActive: Boolean,
  private val softwareDecodeActive: Boolean,
) : MediaCodecVideoRenderer(
  context,
  codecAdapterFactory,
  mediaCodecSelector,
  allowedJoiningTimeMs,
  enableDecoderFallback,
  eventHandler,
  eventListener,
  maxDroppedFramesToNotify,
) {
  // Media3 1.10.1 has no public switch for GL SDR mapping on this renderer path.
  // Limit the compatibility exception to this override and recheck it on every Media3 bump.
  @android.annotation.SuppressLint("RestrictedApi")
  override fun createPlaybackVideoGraphWrapper(
    context: Context,
    videoFrameReleaseControl: VideoFrameReleaseControl,
  ): PlaybackVideoGraphWrapper {
    return super.createPlaybackVideoGraphWrapper(context, videoFrameReleaseControl).apply {
      setRequestOpenGlToneMapping(colorSafeActive)
    }
  }

  override fun getMediaFormat(
    format: Format,
    codecMimeType: String,
    codecMaxValues: CodecMaxValues,
    codecOperatingRate: Float,
    deviceNeedsNoPostProcessWorkaround: Boolean,
    tunnelingAudioSessionId: Int,
  ): MediaFormat {
    val ci = format.colorInfo
    val isHdr = ColorInfo.isTransferHdr(ci)
    val hdrDecision = VideoEnhanceParams.resolveHdrPipelineDecision(
      isHdr = isHdr,
      isBt2020ColorSpace = ci?.colorSpace == C.COLOR_SPACE_BT2020,
      hasHdrStaticInfo = ci?.hdrStaticInfo != null,
      colorSafeActive = colorSafeActive,
      sharpenPipelineActive = sharpenPipelineActive,
      sdkInt = Build.VERSION.SDK_INT,
    )
    val stripColorInfo = ci != null && (
      // MStar legacy OMX HALs mis-apply explicit SDR color-range/standard keys on live streams.
      // Only apply when hardware decoding is active so software decoders keep accurate color metadata.
      (!isHdr && !softwareDecodeActive && DeviceMediaCapabilities.hasLegacyMstarOmx) ||
        hdrDecision.stripLegacyHdrColorInfo
      )
    val effectiveFormat = if (stripColorInfo) {
      format.buildUpon().setColorInfo(null).build()
    } else {
      format
    }
    val mediaFormat = super.getMediaFormat(
      effectiveFormat,
      codecMimeType,
      codecMaxValues,
      codecOperatingRate,
      deviceNeedsNoPostProcessWorkaround,
      tunnelingAudioSessionId,
    )
    // Skip decoder-level HDR->SDR tone mapping when Media3's OpenGL tone-mapping graph is active so
    // the output is never double-tonemapped.
    if (hdrDecision.requestDecoderSdrToneMapping && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
      mediaFormat.setInteger(MediaFormat.KEY_COLOR_TRANSFER_REQUEST, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
    }
    AppLog.i(
      "CatTV-Player",
      "videoMediaFormat mime=$codecMimeType ${format.width}x${format.height} colorInfo=$ci strip=$stripColorInfo decSdrTonemap=${hdrDecision.requestDecoderSdrToneMapping} glSdrTonemap=${sharpenPipelineActive && hdrDecision.requestOpenGlToneMapping} colorSafe=$colorSafeActive sharpen=$sharpenPipelineActive api=${Build.VERSION.SDK_INT}",
    )
    return mediaFormat
  }

  override fun onOutputFormatChanged(format: Format, mediaFormat: MediaFormat?) {
    super.onOutputFormatChanged(format, mediaFormat)
    if (mediaFormat != null) {
      val outTransfer = if (mediaFormat.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
        runCatching { mediaFormat.getInteger(MediaFormat.KEY_COLOR_TRANSFER) }.getOrNull()
      } else {
        null
      }
      val outStandard = if (mediaFormat.containsKey(MediaFormat.KEY_COLOR_STANDARD)) {
        runCatching { mediaFormat.getInteger(MediaFormat.KEY_COLOR_STANDARD) }.getOrNull()
      } else {
        null
      }
      val outRange = if (mediaFormat.containsKey(MediaFormat.KEY_COLOR_RANGE)) {
        runCatching { mediaFormat.getInteger(MediaFormat.KEY_COLOR_RANGE) }.getOrNull()
      } else {
        null
      }
      if (outTransfer != null || outStandard != null || outRange != null) {
        AppLog.i(
          "CatTV-Player",
          "decoderOutputColor ${format.width}x${format.height} transfer=$outTransfer standard=$outStandard range=$outRange colorSafe=$colorSafeActive sharpen=$sharpenPipelineActive",
        )
      }
    }
  }
}
