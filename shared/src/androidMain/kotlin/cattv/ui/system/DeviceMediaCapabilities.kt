package cattv.ui.system

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import cattv.util.AppLog

/**
 * Queries Android's [MediaCodecList] once to detect true hardware-accelerated video decoder capabilities.
 * Used to unlock HEVC (H.265) high-efficiency streams on capable TV boxes (e.g. Amlogic S905X4)
 * while safely staying on AVC (H.264) on legacy boxes that only have software HEVC decoders.
 */
object DeviceMediaCapabilities {
  val supportsHardwareHevc: Boolean by lazy {
    hasHardwareDecoder("video/hevc").also {
      AppLog.i("CatTV-Codec", "hardware HEVC decoder supported=$it")
    }
  }

  val supportsHardwareAv1: Boolean by lazy {
    hasHardwareDecoder("video/av01").also {
      AppLog.i("CatTV-Codec", "hardware AV1 decoder supported=$it")
    }
  }

  val supportsTunneledPlayback: Boolean by lazy {
    hasTunneledVideoDecoder("video/avc").also {
      AppLog.i("CatTV-Codec", "hardware tunneled playback supported=$it")
    }
  }

  private fun hasTunneledVideoDecoder(mimeType: String): Boolean {
    return runCatching {
      val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
      list.codecInfos.any { info ->
        !info.isEncoder &&
          isHardwareCodec(info) &&
          info.supportedTypes.any { it.equals(mimeType, ignoreCase = true) } &&
          runCatching {
            info.getCapabilitiesForType(mimeType)
              .isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_TunneledPlayback)
          }.getOrDefault(false)
      }
    }.getOrDefault(false)
  }

  private fun hasHardwareDecoder(mimeType: String): Boolean {
    return runCatching {
      val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
      list.codecInfos.any { info ->
        !info.isEncoder &&
          info.supportedTypes.any { it.equals(mimeType, ignoreCase = true) } &&
          isHardwareCodec(info)
      }
    }.getOrDefault(false)
  }

  private fun isHardwareCodec(info: MediaCodecInfo): Boolean {
    val name = info.name.lowercase()
    val looksSoftware = name.startsWith("omx.google.") ||
      name.startsWith("c2.android.") ||
      name.startsWith("omx.ffmpeg.") ||
      name.contains(".sw.") ||
      name.contains("software")
    if (looksSoftware) return false
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      info.isHardwareAccelerated
    } else {
      true
    }
  }
}
