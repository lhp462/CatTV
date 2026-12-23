package cattv.ui.system

import android.content.Context
import android.hardware.display.DisplayManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.view.Display
import cattv.util.AppLog
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

enum class VideoSocFamily(val label: String) {
  MstarMtkTv("MediaTek / MStar TV"),
  MediaTekMobile("MediaTek 移动平台"),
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
  private val warmUpStarted = AtomicBoolean(false)

  /**
   * Pre-populates [MediaCodecList] and SoC hardware profiles after the first content frame.
   * Earlier player/settings opens still initialize the same lazy values on demand.
   */
  fun warmUpAsync() {
    if (!warmUpStarted.compareAndSet(false, true)) return
    Thread(
      {
        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
        runCatching {
          decoderInfos
          socFamily
          supportsHardwareHevc
          supportsHardwareAv1
          primaryAvcDecoder
          hasDolbyVisionDecoder
        }
      },
      "cattv-media-caps-warmup",
    ).apply {
      isDaemon = true
      start()
    }
  }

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

  private val MTK_TV_CHIP_REGEX = Regex("(?:^|[^a-z0-9])mt(58|96|99|92|86)\\d+")
  private val MTK_MOBILE_CHIP_REGEX = Regex("(?:^|[^a-z0-9])mt(67|68|69)\\d+")
  private val ROCKCHIP_REGEX = Regex("(?:^|[^a-z0-9])rk3\\d+")
  private val REALTEK_REGEX = Regex("(?:^|[^a-z0-9])rtd\\d+")
  private val ALLWINNER_REGEX = Regex("(?:^|[^a-z0-9])sun\\d+i")

  /**
   * True when the primary hardware video decoder uses Android Codec2 (`c2.*`) rather than legacy OMX (`OMX.*`).
   */
  val primaryVideoDecoderUsesCodec2: Boolean by lazy {
    val primary = primaryHevcDecoder ?: primaryAvcDecoder ?: return@lazy false
    primary.startsWith("c2.", ignoreCase = true)
  }

  val socFamily: VideoSocFamily by lazy {
    val names = hardwareVideoDecoderNames.map { it.lowercase() }
    val hw = "${Build.HARDWARE} ${Build.BOARD} ${Build.DEVICE} ${Build.PRODUCT}".lowercase()
    val hasMtkDecoder = names.any {
      it.startsWith("omx.ms.") ||
        it.startsWith("c2.mtk.") ||
        it.startsWith("c2.mediatek.") ||
        it.startsWith("omx.mtk.")
    }
    val detected = when {
      hasLegacyMstarOmx || MTK_TV_CHIP_REGEX.containsMatchIn(hw) -> VideoSocFamily.MstarMtkTv
      MTK_MOBILE_CHIP_REGEX.containsMatchIn(hw) -> VideoSocFamily.MediaTekMobile
      hasMtkDecoder -> VideoSocFamily.MstarMtkTv
      names.any { it.startsWith("omx.amlogic.") || it.startsWith("c2.amlogic.") } ||
        "amlogic" in hw || "meson" in hw -> VideoSocFamily.Amlogic
      names.any { it.startsWith("omx.rk.") || it.startsWith("c2.rk.") } ||
        ROCKCHIP_REGEX.containsMatchIn(hw) || "rockchip" in hw -> VideoSocFamily.Rockchip
      names.any { it.startsWith("omx.realtek.") || it.startsWith("c2.rtk.") } ||
        "realtek" in hw || REALTEK_REGEX.containsMatchIn(hw) -> VideoSocFamily.Realtek
      names.any { it.startsWith("omx.allwinner.") || it.startsWith("c2.allwinner.") } ||
        ALLWINNER_REGEX.containsMatchIn(hw) || "allwinner" in hw -> VideoSocFamily.Allwinner
      names.any { it.startsWith("omx.hisi.") || it.startsWith("c2.hisi.") } -> VideoSocFamily.HiSilicon
      names.any { it.startsWith("c2.qti.") || it.startsWith("omx.qcom.") } -> VideoSocFamily.Qualcomm
      names.any { it.startsWith("c2.exynos.") || it.startsWith("omx.exynos.") } -> VideoSocFamily.Exynos
      else -> VideoSocFamily.Generic
    }
    AppLog.i(
      "CatTV-Codec",
      "device=${Build.MANUFACTURER}/${Build.MODEL} (${Build.DEVICE}, API ${Build.VERSION.SDK_INT}) soc=$detected legacyMstarOmx=$hasLegacyMstarOmx c2=$primaryVideoDecoderUsesCodec2 dovi=$hasDolbyVisionDecoder",
    )
    detected
  }

  /**
   * MStar / MediaTek smart TVs apply aggressive hardware PQ / dynamic backlight / color-range stretching on direct
   * `SurfaceView` video overlays, causing live streams to appear blown out. Routing through `TextureView` (still
   * hardware-decoded, composited into the calibrated GPU sRGB plane) resolves this cleanly.
   *
   * Generalized gating:
   * - Never forces TV ColorSafe on smartphones/tablets (`isSystemTv == false`), preserving zero-copy `SurfaceView`
   *   and native OLED HDR on MediaTek Dimensity/Helio phones.
   * - Always protects legacy `OMX.MS.*` TVs and standard/high-RAM MTK TVs (including 3 GB quad-core MT9653/MT9652).
   */
  fun shouldUseColorSafeByDefault(isLowSpec: Boolean, isSystemTv: Boolean = true): Boolean {
    if (hasLegacyMstarOmx) return true
    if (!isSystemTv) return false
    if (socFamily == VideoSocFamily.MstarMtkTv && !isLowSpec) return true
    return false
  }

  /**
   * Generalized async MediaCodec queueing policy based on OS & Codec2 capabilities rather than vendor whitelists:
   * - Android 12+ (API 31+): Media3 already enables async queueing automatically.
   * - Android 11 (API 30): enable whenever the primary hardware decoder is modern Codec2 (`c2.*`), avoiding legacy
   *   OMX callback stalls across all SoC vendors.
   * - Android 8–10 (API 26–29): stay on Media3's conservative default sync queueing.
   */
  fun shouldForceAsyncCodecQueueing(): Boolean {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) return false
    if (Build.VERSION.SDK_INT == Build.VERSION_CODES.R) {
      return primaryVideoDecoderUsesCodec2
    }
    return false
  }

  fun isDolbyVisionCodecName(name: String): Boolean {
    val n = name.lowercase()
    return "dolby_vision" in n || "dolby.vision" in n || ".dvhe." in n || ".dvav." in n || ".dvav1." in n
  }

  fun isSoftwareCodecName(name: String): Boolean {
    val n = name.lowercase()
    return n.startsWith("omx.google.") ||
      n.startsWith("c2.android.") ||
      n.startsWith("c2.google.") ||
      n.startsWith("c2.dav1d.") ||
      n.startsWith("omx.ffmpeg.") ||
      n.startsWith("omx.ittiam.") ||
      n.startsWith("omx.pv.") ||
      n.endsWith(".sw") ||
      n.contains(".sw.") ||
      n.contains("swvdec") ||
      n.contains("software")
  }

  fun buildMediaSummary(context: Context): DeviceMediaSummary {
    val isLowSpec = isLowSpecAndroidDevice(context)
    val isTv = isSystemAndroidTv(context)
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

    val strategy = if (shouldUseColorSafeByDefault(isLowSpec = isLowSpec, isSystemTv = isTv)) {
      "智能适配 → 色彩防过曝 (GPU sRGB)"
    } else {
      "智能适配 → 硬件直出 (SurfaceView 零拷贝)"
    }

    val socLabel = if (!isTv && socFamily == VideoSocFamily.MstarMtkTv) {
      VideoSocFamily.MediaTekMobile.label
    } else {
      socFamily.label
    }

    return DeviceMediaSummary(
      deviceModel = model,
      androidVersion = androidVer,
      socFamilyLabel = socLabel,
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
      val caps = display.hdrCapabilities
      val rawTypes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        val modeTypes = runCatching { display.mode?.supportedHdrTypes }.getOrNull()
        if (modeTypes != null && modeTypes.isNotEmpty()) {
          modeTypes
        } else {
          caps?.supportedHdrTypes ?: IntArray(0)
        }
      } else {
        caps?.supportedHdrTypes ?: IntArray(0)
      }
      val types = rawTypes.toList().mapNotNull { t ->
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
        val nits = caps?.desiredMaxLuminance?.takeIf { it > 1f }?.roundToInt()
        val suffix = if (nits != null) " (${nits} nits)" else ""
        types.joinToString(" / ") + suffix
      }
    }.getOrDefault("标准 SDR 显示")
  }

  private fun findPrimaryHardwareDecoder(mimeType: String): String? {
    // Prefer non-Dolby-Vision, non-secure, non-alias hardware decoders verified to handle at least 1080p30.
    // Query CodecCapabilities only once per matching candidate using the exact reported MIME type.
    val candidates = decoderInfos.filter { info ->
      if (!isHardwareCodec(info) || info.name.endsWith(".secure", ignoreCase = true)) return@filter false
      val matchedType = info.supportedTypes.firstOrNull { it.equals(mimeType, ignoreCase = true) } ?: return@filter false
      val caps = runCatching { info.getCapabilitiesForType(matchedType) }.getOrNull() ?: return@filter true
      val secureRequired = runCatching {
        caps.isFeatureRequired(MediaCodecInfo.CodecCapabilities.FEATURE_SecurePlayback)
      }.getOrDefault(false)
      if (secureRequired) return@filter false
      if (!mimeType.startsWith("video/", ignoreCase = true)) return@filter true
      val videoCaps = caps.videoCapabilities ?: return@filter true
      runCatching { videoCaps.areSizeAndRateSupported(1920, 1080, 30.0) }.getOrDefault(true)
    }
    val isNonAlias: (MediaCodecInfo) -> Boolean = { info ->
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) !info.isAlias else true
    }
    return candidates.firstOrNull { !isDolbyVisionCodecName(it.name) && isNonAlias(it) }?.name
      ?: candidates.firstOrNull { !isDolbyVisionCodecName(it.name) }?.name
      ?: candidates.firstOrNull { isNonAlias(it) }?.name
      ?: candidates.firstOrNull()?.name
  }

  private fun isHardwareCodec(info: MediaCodecInfo): Boolean {
    if (isSoftwareCodecName(info.name)) return false
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      info.isHardwareAccelerated
    } else {
      true
    }
  }
}
