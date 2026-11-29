package cattv.ui.system

import android.content.Context
import android.hardware.display.DisplayManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.view.Display
import cattv.util.AppLog
import kotlin.math.roundToInt

enum class VideoSocFamily(val label: String) {
  MstarMtk("MediaTek / MStar TV"),
  Amlogic("Amlogic 晶晨"),
  Rockchip("Rockchip 瑞芯微"),
  Realtek("Realtek 瑞昱"),
  Allwinner("Allwinner 全志"),
  HiSilicon("HiSilicon 海思"),
  Qualcomm("Qualcomm 高通"),
  Exynos("Samsung Exynos"),
  Generic("通用 Android 设备"),
}

/**
 * Queries Android's [MediaCodecList], [Build], and [Display] once to build a cross-device
 * hardware compatibility profile (TCL/雷鸟 MTK/MStar, Sony/Hisense/Xiaomi TVs, Amlogic boxes,
 * Rockchip/Realtek devices, phones, etc.).
 */
object DeviceMediaCapabilities {
  private val decoderInfos: List<MediaCodecInfo> by lazy {
    runCatching {
      MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder }
    }.getOrDefault(emptyList())
  }

  private val hardwareVideoDecoderNames: List<String> by lazy {
    decoderInfos
      .filter { info ->
        isHardwareCodec(info) && info.supportedTypes.any { it.startsWith("video/", ignoreCase = true) }
      }
      .map { it.name }
      .distinct()
  }

  val primaryAvcDecoder: String? by lazy { findPrimaryHardwareDecoder("video/avc") }
  val primaryHevcDecoder: String? by lazy { findPrimaryHardwareDecoder("video/hevc") }
  val primaryAv1Decoder: String? by lazy { findPrimaryHardwareDecoder("video/av01") }

  val supportsHardwareHevc: Boolean by lazy {
    (primaryHevcDecoder != null).also {
      AppLog.i("CatTV-Codec", "hardware HEVC decoder supported=$it name=${primaryHevcDecoder ?: "none"}")
    }
  }

  val supportsHardwareAv1: Boolean by lazy {
    (primaryAv1Decoder != null).also {
      AppLog.i("CatTV-Codec", "hardware AV1 decoder supported=$it name=${primaryAv1Decoder ?: "none"}")
    }
  }

  val hasDolbyVisionDecoder: Boolean by lazy {
    decoderInfos.any { info ->
      isHardwareCodec(info) && (
        info.supportedTypes.any { it.equals("video/dolby-vision", ignoreCase = true) } ||
          info.name.contains("dolby_vision", ignoreCase = true)
        )
    }
  }

  /**
   * True on MStar/MediaTek smart TVs using legacy `OMX.MS.*` decoders (e.g. TCL/FFALCON `tcl_mt5879_cn`,
   * many Hisense/Xiaomi/Skyworth/Sony MTK TVs on Android 9–11).
   */
  val hasLegacyMstarOmx: Boolean by lazy {
    hardwareVideoDecoderNames.any { it.startsWith("omx.ms.", ignoreCase = true) }
  }

  val socFamily: VideoSocFamily by lazy {
    val names = hardwareVideoDecoderNames.map { it.lowercase() }
    val hw = "${Build.HARDWARE} ${Build.BOARD} ${Build.DEVICE} ${Build.PRODUCT}".lowercase()
    val detected = when {
      names.any { it.startsWith("omx.ms.") || it.startsWith("c2.mtk.") || it.startsWith("omx.mtk.") } ||
        Regex("\\bmt(58|96|99|92|86)\\d+").containsMatchIn(hw) -> VideoSocFamily.MstarMtk
      names.any { it.startsWith("omx.amlogic.") || it.startsWith("c2.amlogic.") } ||
        "amlogic" in hw || "meson" in hw -> VideoSocFamily.Amlogic
      names.any { it.startsWith("omx.rk.") || it.startsWith("c2.rk.") } ||
        "rk3" in hw || "rockchip" in hw -> VideoSocFamily.Rockchip
      names.any { it.startsWith("omx.realtek.") || it.startsWith("c2.rtk.") } ||
        "realtek" in hw || "rtd" in hw -> VideoSocFamily.Realtek
      names.any { it.startsWith("omx.allwinner.") || it.startsWith("c2.allwinner.") } ||
        "sun" in hw && "allwinner" in hw -> VideoSocFamily.Allwinner
      names.any { it.startsWith("omx.hisi.") || it.startsWith("c2.hisi.") } -> VideoSocFamily.HiSilicon
      names.any { it.startsWith("c2.qti.") || it.startsWith("omx.qcom.") } -> VideoSocFamily.Qualcomm
      names.any { it.startsWith("c2.exynos.") || it.startsWith("omx.exynos.") } -> VideoSocFamily.Exynos
      else -> VideoSocFamily.Generic
    }
    AppLog.i(
      "CatTV-Codec",
      "device=${Build.MANUFACTURER}/${Build.MODEL} (${Build.DEVICE}, API ${Build.VERSION.SDK_INT}) soc=$detected legacyMstarOmx=$hasLegacyMstarOmx dovi=$hasDolbyVisionDecoder",
    )
    detected
  }

  val supportsTunneledPlayback: Boolean by lazy {
    // MStar/MTK Android 9-11 tunneled paths frequently bypass color correction / cause washed-out or overexposed video.
    if (hasLegacyMstarOmx && Build.VERSION.SDK_INT <= 30) {
      AppLog.i("CatTV-Codec", "hardware tunneled playback skipped on legacy OMX.MS Android ${Build.VERSION.SDK_INT}")
      false
    } else {
      hasTunneledVideoDecoder("video/avc").also {
        AppLog.i("CatTV-Codec", "hardware tunneled playback supported=$it")
      }
    }
  }

  /**
   * MStar / MediaTek smart TVs (`OMX.MS.*`, MT5879/MT9653/MT9952, etc.) apply aggressive hardware PQ /
   * dynamic backlight / color-range stretching on direct `SurfaceView` video overlays, causing live streams
   * across all platforms to appear blown out / overexposed. Routing through `TextureView` (still hardware-decoded,
   * composited into the calibrated GPU sRGB plane) resolves this cleanly while keeping Amlogic/low-spec boxes on
   * zero-copy `SurfaceView`.
   */
  fun shouldUseColorSafeByDefault(isLowSpec: Boolean): Boolean {
    if (hasLegacyMstarOmx) return true
    if (socFamily == VideoSocFamily.MstarMtk && !isLowSpec) return true
    return false
  }

  /**
   * Media3 enables async MediaCodec queueing automatically on Android 12+ (API 31+).
   * On Android 8-11, only force async queueing on SoCs verified to benefit without OMX callback quirks.
   */
  fun shouldForceAsyncCodecQueueing(): Boolean {
    if (Build.VERSION.SDK_INT >= 31) return false
    return socFamily == VideoSocFamily.Amlogic || socFamily == VideoSocFamily.Qualcomm
  }

  fun isDolbyVisionCodecName(name: String): Boolean {
    val n = name.lowercase()
    return "dolby_vision" in n || "dolby.vision" in n || ".dvhe." in n || ".dvav." in n || ".dvav1." in n
  }

  fun buildMediaSummary(context: Context): DeviceMediaSummary {
    val isLowSpec = isLowSpecAndroidDevice(context)
    val model = buildString {
      val m = Build.MODEL.orEmpty().trim()
      val d = Build.DEVICE.orEmpty().trim()
      if (d.isNotEmpty() && !m.equals(d, ignoreCase = true)) {
        append(d).append(" / ").append(m)
      } else {
        append(m.ifEmpty { d.ifEmpty { "Unknown" } })
      }
    }
    val androidVer = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"

    val hdrLabel = queryDisplayHdrLabel(context)
    val decoders = buildList {
      primaryHevcDecoder?.let { add("HEVC: $it") } ?: add("HEVC: 软解")
      primaryAvcDecoder?.let { add("AVC: $it") }
      if (supportsHardwareAv1) primaryAv1Decoder?.let { add("AV1: $it") }
    }.joinToString(" · ")

    val strategy = if (shouldUseColorSafeByDefault(isLowSpec)) {
      "智能适配 → 色彩防过曝 (GPU sRGB)"
    } else {
      "智能适配 → 硬件直出 (SurfaceView 零拷贝)"
    }

    return DeviceMediaSummary(
      deviceModel = model,
      androidVersion = androidVer,
      socFamilyLabel = socFamily.label,
      displayHdrLabel = hdrLabel,
      decodersLabel = decoders,
      autoRenderStrategyLabel = strategy,
    )
  }

  @Suppress("DEPRECATION")
  private fun queryDisplayHdrLabel(context: Context): String {
    return runCatching {
      val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
      val display = dm?.getDisplay(Display.DEFAULT_DISPLAY) ?: return@runCatching "标准 SDR 显示"
      val caps = display.hdrCapabilities ?: return@runCatching "标准 SDR 显示"
      val types = caps.supportedHdrTypes.toList().mapNotNull { t ->
        when (t) {
          Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION -> "DoVi"
          Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS -> "HDR10+"
          Display.HdrCapabilities.HDR_TYPE_HDR10 -> "HDR10"
          Display.HdrCapabilities.HDR_TYPE_HLG -> "HLG"
          else -> null
        }
      }.distinct()
      if (types.isEmpty()) {
        "标准 SDR 显示"
      } else {
        val nits = caps.desiredMaxLuminance.takeIf { it > 1f }?.roundToInt()
        val suffix = if (nits != null) " (${nits} nits)" else ""
        types.joinToString(" / ") + suffix
      }
    }.getOrDefault("标准 SDR 显示")
  }

  private fun findPrimaryHardwareDecoder(mimeType: String): String? {
    // Prefer non-Dolby-Vision standard hardware decoders (avoid OMX.MS.AVC.DOLBY_VISION.Decoder for normal AVC/AV1).
    val candidates = decoderInfos.filter { info ->
      isHardwareCodec(info) &&
        info.supportedTypes.any { it.equals(mimeType, ignoreCase = true) }
    }
    return candidates.firstOrNull { !isDolbyVisionCodecName(it.name) }?.name
      ?: candidates.firstOrNull()?.name
  }

  private fun hasTunneledVideoDecoder(mimeType: String): Boolean {
    return runCatching {
      decoderInfos.any { info ->
        isHardwareCodec(info) &&
          !isDolbyVisionCodecName(info.name) &&
          info.supportedTypes.any { it.equals(mimeType, ignoreCase = true) } &&
          runCatching {
            info.getCapabilitiesForType(mimeType)
              .isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_TunneledPlayback)
          }.getOrDefault(false)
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
