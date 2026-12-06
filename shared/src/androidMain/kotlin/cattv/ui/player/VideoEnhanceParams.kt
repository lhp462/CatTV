package cattv.ui.player

/**
 * Adaptive shader parameters driven by live stream telemetry (bitrate, resolution, FPS, codec).
 *
 * All values stay in safe perceptual envelopes so low-bitrate streams suppress compression blocking
 * instead of magnifying it, while clean high-bitrate streams receive full edge enhancement.
 */
internal data class VideoEnhanceAdaptiveParams(
  val sharpnessScale: Float = 1.0f,
  val noiseFloor: Float = VideoEnhanceParams.DEFAULT_NOISE_FLOOR,
  val debandStrengthScale: Float = 1.0f,
)

/**
 * Resolved HDR color-pipeline policy for a given stream and renderer configuration.
 */
internal data class HdrPipelineDecision(
  val bypassGlPipeline: Boolean,
  val requestOpenGlToneMapping: Boolean,
  val requestDecoderSdrToneMapping: Boolean,
  val stripLegacyHdrColorInfo: Boolean,
)

/**
 * Pure-Kotlin parameter math and color-pipeline policies for [VideoEnhanceGlEffect] and
 * `StreamPlayer.android.kt` (isolated from Android GL classes so every invariant is JVM unit-tested).
 */
internal object VideoEnhanceParams {
  /** Official AMD FidelityFX FSR 1.0 RCAS hard safety cap (`0.25 - 1/16`). Never exceeded. */
  const val RCAS_SAFETY_LIMIT: Float = 0.1875f

  /** Default luma compression noise floor (~2/255) before live bitrate telemetry stabilizes. */
  const val DEFAULT_NOISE_FLOOR: Float = 0.008f
  const val MIN_NOISE_FLOOR: Float = 0.006f
  const val MAX_NOISE_FLOOR: Float = 0.018f

  const val MIN_SHARPNESS_SCALE: Float = 0.60f
  const val MAX_SHARPNESS_SCALE: Float = 1.00f

  const val MIN_DEBAND_RADIUS_PX: Float = 5.0f
  const val MAX_DEBAND_RADIUS_PX: Float = 12.0f

  const val MIN_DEBAND_THRESHOLD: Float = 0.014f
  const val MAX_DEBAND_THRESHOLD: Float = 0.032f

  const val ADAPTIVE_EMA_ALPHA: Float = 0.25f

  /**
   * Relative coding-efficiency multiplier so HEVC / AV1 streams at lower raw bpp are not
   * over-penalized compared to H.264 (AVC).
   */
  fun codecEfficiencyFactor(codecShortName: String): Float = when (codecShortName.trim().uppercase()) {
    "AV1" -> 1.65f
    "HEVC", "H265", "H.265", "VP9" -> 1.40f
    else -> 1.0f
  }

  /**
   * Computes target adaptive shader parameters from measured stream metrics.
   * Returns neutral defaults while bitrate / dimensions / FPS are not yet available.
   */
  fun computeTargetAdaptiveParams(
    width: Int,
    height: Int,
    fps: Int,
    bitrateKbps: Int,
    codecShortName: String,
  ): VideoEnhanceAdaptiveParams {
    if (width <= 0 || height <= 0 || fps <= 0 || bitrateKbps <= 0) {
      return VideoEnhanceAdaptiveParams()
    }
    val pixelsPerSecond = width.toDouble() * height.toDouble() * fps.toDouble()
    val rawBpp = ((bitrateKbps.toDouble() * 1000.0) / pixelsPerSecond).toFloat()
    val effectiveBpp = rawBpp * codecEfficiencyFactor(codecShortName)

    // Map effective bpp across [0.025 .. 0.075] -> t in [0 .. 1].
    // e.g. 1080p60 AVC @ 3Mbps (~0.024 bpp) -> t=0; 1080p60 AVC @ 10Mbps (~0.080 bpp) -> t=1.
    val qualityT = ((effectiveBpp - 0.025f) / 0.050f).coerceIn(0f, 1f)
    val sharpnessScale = MIN_SHARPNESS_SCALE + (MAX_SHARPNESS_SCALE - MIN_SHARPNESS_SCALE) * qualityT
    val noiseFloor = MAX_NOISE_FLOOR - (MAX_NOISE_FLOOR - MIN_NOISE_FLOOR) * qualityT
    val debandStrengthScale = 1.25f - 0.30f * qualityT
    return VideoEnhanceAdaptiveParams(
      sharpnessScale = sharpnessScale,
      noiseFloor = noiseFloor,
      debandStrengthScale = debandStrengthScale,
    )
  }

  /**
   * Exponential moving average smoothing to prevent visible sharpness/noise-gate pumping during
   * transient HLS burst bitrate dips.
   */
  fun smoothAdaptiveParams(
    current: VideoEnhanceAdaptiveParams,
    target: VideoEnhanceAdaptiveParams,
    alpha: Float = ADAPTIVE_EMA_ALPHA,
  ): VideoEnhanceAdaptiveParams {
    val a = alpha.coerceIn(0f, 1f)
    val inv = 1f - a
    return VideoEnhanceAdaptiveParams(
      sharpnessScale = (current.sharpnessScale * inv + target.sharpnessScale * a)
        .coerceIn(MIN_SHARPNESS_SCALE, MAX_SHARPNESS_SCALE),
      noiseFloor = (current.noiseFloor * inv + target.noiseFloor * a)
        .coerceIn(MIN_NOISE_FLOOR, MAX_NOISE_FLOOR),
      debandStrengthScale = (current.debandStrengthScale * inv + target.debandStrengthScale * a)
        .coerceIn(0.80f, 1.35f),
    )
  }

  /**
   * AMD FidelityFX CAS peak weight: `-1.0 / mix(8.0, 5.0, effectiveSharpness)` strictly in `[-0.20, -0.125]`.
   */
  fun computeCasPeak(baseSharpness: Float, sharpnessScale: Float = 1.0f): Float {
    val effectiveS = (baseSharpness.coerceIn(0f, 1f) * sharpnessScale.coerceIn(0f, 1f)).coerceIn(0f, 1f)
    return -1f / (8f - 3f * effectiveS)
  }

  /**
   * Decoupled AMD FSR1 RCAS sharpness multiplier in `[0, 1]`.
   * The shader independently clamps per-channel lobe to `[-RCAS_SAFETY_LIMIT, 0]` (`-0.1875`)
   * before multiplying by this sharpness scalar, guaranteeing `1 + 4*w >= 0.25` at all times.
   */
  fun computeRcasSharpness(baseSharpness: Float, sharpnessScale: Float = 1.0f): Float {
    return (baseSharpness.coerceIn(0f, 1f) * sharpnessScale.coerceIn(0f, 1f)).coerceIn(0f, 1f)
  }

  /**
   * Resolution-proportional randomized deband half-extent in source pixels, sized (`8px` at 1080p,
   * up to `22.6px` diagonal diameter) to stay within Mali-G31's 16x16 L1 texture cache tile.
   */
  fun computeDebandRadiusPx(inputHeight: Int): Float {
    val safeHeight = inputHeight.coerceAtLeast(240).toFloat()
    return (8f * (safeHeight / 1080f)).coerceIn(MIN_DEBAND_RADIUS_PX, MAX_DEBAND_RADIUS_PX)
  }

  /**
   * Per-tap bilateral deband threshold parameterized by `VideoSharpenMode.Deband.sharpness` and
   * live bitrate compression level.
   */
  fun computeDebandThreshold(modeStrength: Float, debandStrengthScale: Float = 1.0f): Float {
    val base = 0.016f + modeStrength.coerceIn(0f, 1f) * 0.030f
    return (base * debandStrengthScale.coerceIn(0.75f, 1.35f)).coerceIn(MIN_DEBAND_THRESHOLD, MAX_DEBAND_THRESHOLD)
  }

  /**
   * High-FPS drop-frame step-down policy:
   * - `Fsr` (highest ALU) steps down seamlessly to `Standard` (luma-only CAS, ~1/3 ALU, zero ExoPlayer rebuild).
   * - `Standard` and `Deband` revert directly to `Off` (zero-copy hardware path) so we never swap
   *   sharpening into wide-radius debanding behind the user's back.
   */
  fun nextDowngradedSharpenMode(current: VideoSharpenMode): VideoSharpenMode = when (current) {
    VideoSharpenMode.Fsr -> VideoSharpenMode.Standard
    VideoSharpenMode.Standard, VideoSharpenMode.Deband, VideoSharpenMode.Off -> VideoSharpenMode.Off
  }

  /**
   * Coordinates HDR tone-mapping and GL enhancement bypass across `SurfaceDirect` / `ColorSafe`
   * and Android API levels so HDR streams are never left untonemapped in `ColorSafe` and never
   * waste an idle FP16 GL pass in `SurfaceDirect`.
   */
  fun resolveHdrPipelineDecision(
    isHdr: Boolean,
    isBt2020ColorSpace: Boolean,
    hasHdrStaticInfo: Boolean,
    colorSafeActive: Boolean,
    sharpenPipelineActive: Boolean,
    sdkInt: Int,
  ): HdrPipelineDecision {
    if (!isHdr) {
      return HdrPipelineDecision(
        bypassGlPipeline = false,
        requestOpenGlToneMapping = colorSafeActive,
        requestDecoderSdrToneMapping = false,
        stripLegacyHdrColorInfo = false,
      )
    }
    // In SurfaceDirect mode, our SDR enhancement shader skips HDR anyway; bypass GL for zero-copy native HDR.
    // In ColorSafe mode, Media3's OpenGL HDR->SDR tone mapper requires BT.2020 primaries; bypass malformed HDR.
    val bypassGl = sharpenPipelineActive && (!colorSafeActive || !isBt2020ColorSpace)
    val glRemainsActive = sharpenPipelineActive && !bypassGl
    return HdrPipelineDecision(
      bypassGlPipeline = bypassGl,
      requestOpenGlToneMapping = colorSafeActive,
      requestDecoderSdrToneMapping = colorSafeActive && !glRemainsActive && sdkInt >= 31,
      stripLegacyHdrColorInfo = colorSafeActive && !glRemainsActive && sdkInt < 31 && !hasHdrStaticInfo,
    )
  }
}
