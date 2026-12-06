package cattv.ui.player

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoEnhanceParamsTest {

  @Test
  fun adaptiveParamsReturnNeutralDefaultsWhenMetricsUnavailable() {
    val neutral = VideoEnhanceParams.computeTargetAdaptiveParams(
      width = 1920,
      height = 1080,
      fps = 60,
      bitrateKbps = 0,
      codecShortName = "AVC",
    )
    assertEquals(1.0f, neutral.sharpnessScale, 1e-5f)
    assertEquals(VideoEnhanceParams.DEFAULT_NOISE_FLOOR, neutral.noiseFloor, 1e-5f)
    assertEquals(1.0f, neutral.debandStrengthScale, 1e-5f)
  }

  @Test
  fun adaptiveParamsScaleAcrossBitrateAndCodecEfficiency() {
    // Low-bitrate 1080p60 AVC (3 Mbps -> ~0.024 bpp) should strongly damp sharpening & boost deband.
    val lowAvc = VideoEnhanceParams.computeTargetAdaptiveParams(1920, 1080, 60, 3_000, "AVC")
    assertEquals(VideoEnhanceParams.MIN_SHARPNESS_SCALE, lowAvc.sharpnessScale, 1e-4f)
    assertEquals(VideoEnhanceParams.MAX_NOISE_FLOOR, lowAvc.noiseFloor, 1e-4f)
    assertEquals(1.25f, lowAvc.debandStrengthScale, 1e-4f)

    // Same 3 Mbps in HEVC/AV1 has higher coding efficiency and preserves more sharpness than AVC.
    val lowHevc = VideoEnhanceParams.computeTargetAdaptiveParams(1920, 1080, 60, 3_000, "HEVC")
    val lowAv1 = VideoEnhanceParams.computeTargetAdaptiveParams(1920, 1080, 60, 3_000, "AV1")
    assertTrue(lowHevc.sharpnessScale > lowAvc.sharpnessScale)
    assertTrue(lowAv1.sharpnessScale > lowHevc.sharpnessScale)
    assertTrue(lowHevc.noiseFloor < lowAvc.noiseFloor)

    // High-bitrate 1080p60 AVC (10 Mbps -> ~0.080 bpp) receives full sharpening & minimum noise floor.
    val highAvc = VideoEnhanceParams.computeTargetAdaptiveParams(1920, 1080, 60, 10_000, "AVC")
    assertEquals(VideoEnhanceParams.MAX_SHARPNESS_SCALE, highAvc.sharpnessScale, 1e-4f)
    assertEquals(VideoEnhanceParams.MIN_NOISE_FLOOR, highAvc.noiseFloor, 1e-4f)
    assertEquals(0.95f, highAvc.debandStrengthScale, 1e-4f)
  }

  @Test
  fun emaSmoothingMovesMonotonicallyWithoutOvershoot() {
    val start = VideoEnhanceAdaptiveParams()
    val target = VideoEnhanceParams.computeTargetAdaptiveParams(1920, 1080, 60, 2_500, "AVC")
    val step1 = VideoEnhanceParams.smoothAdaptiveParams(start, target, alpha = 0.25f)
    val step2 = VideoEnhanceParams.smoothAdaptiveParams(step1, target, alpha = 0.25f)

    assertTrue(step1.sharpnessScale < start.sharpnessScale)
    assertTrue(step1.sharpnessScale > target.sharpnessScale)
    assertTrue(step2.sharpnessScale < step1.sharpnessScale)
    assertTrue(step2.sharpnessScale >= target.sharpnessScale)
    assertTrue(step1.noiseFloor > start.noiseFloor)
    assertTrue(step1.noiseFloor < target.noiseFloor)
  }

  @Test
  fun casPeakAndRcasSharpnessRespectOfficialSafetyBounds() {
    // CAS peak stays strictly inside [-0.20, -0.125]
    assertEquals(-0.125f, VideoEnhanceParams.computeCasPeak(0f, 1f), 1e-5f)
    assertEquals(-0.200f, VideoEnhanceParams.computeCasPeak(1f, 1f), 1e-5f)
    val stdPeak = VideoEnhanceParams.computeCasPeak(VideoSharpenMode.Standard.sharpness, 1f)
    assertTrue(stdPeak in -0.20f..-0.125f)

    // RCAS sharpness is decoupled from the fixed -0.1875 AMD safety cap: 1 + 4*w >= 0.25 always.
    val maxRcasSharp = VideoEnhanceParams.computeRcasSharpness(2.5f, 1.5f)
    assertEquals(1.0f, maxRcasSharp, 1e-5f)
    val worstWeight = -VideoEnhanceParams.RCAS_SAFETY_LIMIT * maxRcasSharp
    assertTrue(1f + 4f * worstWeight >= 0.25f - 1e-6f)
  }

  @Test
  fun debandRadiusAndThresholdScaleSafelyAcrossResolutions() {
    assertEquals(5f, VideoEnhanceParams.computeDebandRadiusPx(480), 1e-4f)
    assertEquals(5.3333f, VideoEnhanceParams.computeDebandRadiusPx(720), 1e-3f)
    assertEquals(8f, VideoEnhanceParams.computeDebandRadiusPx(1080), 1e-4f)
    assertEquals(12f, VideoEnhanceParams.computeDebandRadiusPx(2160), 1e-4f)

    val baseThr = VideoEnhanceParams.computeDebandThreshold(VideoSharpenMode.Deband.sharpness, 1.0f)
    val lowBitrateThr = VideoEnhanceParams.computeDebandThreshold(VideoSharpenMode.Deband.sharpness, 1.25f)
    assertTrue(baseThr in VideoEnhanceParams.MIN_DEBAND_THRESHOLD..VideoEnhanceParams.MAX_DEBAND_THRESHOLD)
    assertTrue(lowBitrateThr > baseThr)
    assertTrue(lowBitrateThr <= VideoEnhanceParams.MAX_DEBAND_THRESHOLD)
  }

  @Test
  fun gracefulDropFrameDowngradeStepsDownFsrToStandardBeforeOff() {
    assertEquals(VideoSharpenMode.Standard, VideoEnhanceParams.nextDowngradedSharpenMode(VideoSharpenMode.Fsr))
    assertEquals(VideoSharpenMode.Off, VideoEnhanceParams.nextDowngradedSharpenMode(VideoSharpenMode.Standard))
    assertEquals(VideoSharpenMode.Off, VideoEnhanceParams.nextDowngradedSharpenMode(VideoSharpenMode.Deband))
    assertEquals(VideoSharpenMode.Off, VideoEnhanceParams.nextDowngradedSharpenMode(VideoSharpenMode.Off))
  }

  @Test
  fun hdrPipelinePolicyCoordinatesOpenGlAndDecoderToneMappingWithoutDoubleToneMap() {
    // 1. SurfaceDirect + HDR + enhance active -> bypass GL for zero-copy native HDR passthrough.
    val surfaceDirectHdr = VideoEnhanceParams.resolveHdrPipelineDecision(
      isHdr = true,
      isBt2020ColorSpace = true,
      hasHdrStaticInfo = false,
      colorSafeActive = false,
      sharpenPipelineActive = true,
      sdkInt = 33,
    )
    assertTrue(surfaceDirectHdr.bypassGlPipeline)
    assertFalse(surfaceDirectHdr.requestOpenGlToneMapping)
    assertFalse(surfaceDirectHdr.requestDecoderSdrToneMapping)
    assertFalse(surfaceDirectHdr.stripLegacyHdrColorInfo)

    // 2. ColorSafe + BT.2020 HDR + enhance active + API 33 -> Media3 OpenGL tone-mapping only (no double tonemap).
    val colorSafeGlApi33 = VideoEnhanceParams.resolveHdrPipelineDecision(
      isHdr = true,
      isBt2020ColorSpace = true,
      hasHdrStaticInfo = false,
      colorSafeActive = true,
      sharpenPipelineActive = true,
      sdkInt = 33,
    )
    assertFalse(colorSafeGlApi33.bypassGlPipeline)
    assertTrue(colorSafeGlApi33.requestOpenGlToneMapping)
    assertFalse(colorSafeGlApi33.requestDecoderSdrToneMapping)
    assertFalse(colorSafeGlApi33.stripLegacyHdrColorInfo)

    // 3. ColorSafe + BT.2020 HDR + enhance active + API 29 -> keeps HDR metadata for Media3 OpenGL tone-mapping.
    val colorSafeGlApi29 = VideoEnhanceParams.resolveHdrPipelineDecision(
      isHdr = true,
      isBt2020ColorSpace = true,
      hasHdrStaticInfo = false,
      colorSafeActive = true,
      sharpenPipelineActive = true,
      sdkInt = 29,
    )
    assertFalse(colorSafeGlApi29.bypassGlPipeline)
    assertTrue(colorSafeGlApi29.requestOpenGlToneMapping)
    assertFalse(colorSafeGlApi29.stripLegacyHdrColorInfo)

    // 4. ColorSafe + malformed non-BT.2020 HDR + enhance active -> bypass GL to avoid Media3 checkColors failure.
    val malformedHdrApi31 = VideoEnhanceParams.resolveHdrPipelineDecision(
      isHdr = true,
      isBt2020ColorSpace = false,
      hasHdrStaticInfo = false,
      colorSafeActive = true,
      sharpenPipelineActive = true,
      sdkInt = 31,
    )
    assertTrue(malformedHdrApi31.bypassGlPipeline)
    assertTrue(malformedHdrApi31.requestDecoderSdrToneMapping)

    // 5. ColorSafe + HDR + enhance Off -> decoder tone-mapping on API 31+, legacy strip on API < 31 without static info.
    val colorSafeDirectApi31 = VideoEnhanceParams.resolveHdrPipelineDecision(
      isHdr = true,
      isBt2020ColorSpace = true,
      hasHdrStaticInfo = false,
      colorSafeActive = true,
      sharpenPipelineActive = false,
      sdkInt = 31,
    )
    assertTrue(colorSafeDirectApi31.requestDecoderSdrToneMapping)
    assertFalse(colorSafeDirectApi31.stripLegacyHdrColorInfo)

    val colorSafeDirectApi29 = VideoEnhanceParams.resolveHdrPipelineDecision(
      isHdr = true,
      isBt2020ColorSpace = true,
      hasHdrStaticInfo = false,
      colorSafeActive = true,
      sharpenPipelineActive = false,
      sdkInt = 29,
    )
    assertFalse(colorSafeDirectApi29.requestDecoderSdrToneMapping)
    assertTrue(colorSafeDirectApi29.stripLegacyHdrColorInfo)

    // 6. SDR stream -> never bypasses GL or triggers HDR tone-mapping/stripping.
    val sdr = VideoEnhanceParams.resolveHdrPipelineDecision(
      isHdr = false,
      isBt2020ColorSpace = false,
      hasHdrStaticInfo = false,
      colorSafeActive = true,
      sharpenPipelineActive = true,
      sdkInt = 33,
    )
    assertFalse(sdr.bypassGlPipeline)
    assertFalse(sdr.requestDecoderSdrToneMapping)
    assertFalse(sdr.stripLegacyHdrColorInfo)
  }

  @Test
  fun rcasPerChannelAntiRingingPreventsSaturatedEdgeClippingAndHandlesExtrema() {
    fun evalRcas(e: FloatArray, b: FloatArray, d: FloatArray, f: FloatArray, h: FloatArray, sharp: Float): FloatArray {
      val mn4 = FloatArray(3) { c -> min(min(b[c], d[c]), min(f[c], h[c])) }
      val mx4 = FloatArray(3) { c -> max(max(b[c], d[c]), max(f[c], h[c])) }
      val lobeC = FloatArray(3) { c ->
        val hitMin = min(mn4[c], e[c]) / max(4f * mx4[c], 0.0005f)
        val hitMax = (1f - max(mx4[c], e[c])) / min(4f * mn4[c] - 4f, -0.0005f)
        max(-hitMin, hitMax)
      }
      val lobeMax = max(lobeC[0], max(lobeC[1], lobeC[2]))
      val w = max(-VideoEnhanceParams.RCAS_SAFETY_LIMIT, min(lobeMax, 0f)) * sharp
      val denom = 1f + 4f * w
      assertTrue("RCAS denominator must stay >= 0.25", denom >= 0.25f - 1e-6f)
      return FloatArray(3) { c -> (e[c] + (b[c] + d[c] + f[c] + h[c]) * w) / denom }
    }

    // Saturated bright red pixel surrounded by dim gray: per-channel limiters keep every channel in [0, 1] without clipping!
    val redOut = evalRcas(
      e = floatArrayOf(0.95f, 0.02f, 0.02f),
      b = floatArrayOf(0.40f, 0.20f, 0.20f),
      d = floatArrayOf(0.40f, 0.20f, 0.20f),
      f = floatArrayOf(0.40f, 0.20f, 0.20f),
      h = floatArrayOf(0.40f, 0.20f, 0.20f),
      sharp = VideoSharpenMode.Fsr.sharpness,
    )
    for (ch in redOut) {
      assertFalse(ch.isNaN() || ch.isInfinite())
      assertTrue("Channel $ch exceeded safe [0, 1] range", ch in -0.001f..1.001f)
    }

    // Pure black and pure white must produce finite exact passthrough (zero NaN/Inf).
    val black = floatArrayOf(0f, 0f, 0f)
    val blackOut = evalRcas(black, black, black, black, black, 1f)
    assertEquals(0f, blackOut[0], 1e-6f)
    assertEquals(0f, blackOut[1], 1e-6f)
    assertEquals(0f, blackOut[2], 1e-6f)

    val white = floatArrayOf(1f, 1f, 1f)
    val whiteOut = evalRcas(white, white, white, white, white, 1f)
    assertEquals(1f, whiteOut[0], 1e-6f)
    assertEquals(1f, whiteOut[1], 1e-6f)
    assertEquals(1f, whiteOut[2], 1e-6f)
  }

  @Test
  fun lumaOnlyCasPreservesCbCrChromaInvariance() {
    fun luma(c: FloatArray) = 0.2126f * c[0] + 0.7152f * c[1] + 0.0722f * c[2]

    // Mid-tone orange pixel on a sharp luminance edge: adding scalar headroom-clamped delta keeps (R-Y, B-Y) exact.
    val e = floatArrayOf(0.75f, 0.45f, 0.25f)
    val b = floatArrayOf(0.45f, 0.25f, 0.15f)
    val d = floatArrayOf(0.45f, 0.25f, 0.15f)
    val f = floatArrayOf(0.75f, 0.45f, 0.25f)
    val h = floatArrayOf(0.75f, 0.45f, 0.25f)

    val lb = luma(b); val ld = luma(d); val le = luma(e); val lf = luma(f); val lh = luma(h)
    val mn = min(min(min(ld, le), min(lf, lb)), lh)
    val mx = max(max(max(ld, le), max(lf, lb)), lh)
    val amp = sqrt((min(mn, 1f - mx) / max(mx, 0.0005f)).coerceIn(0f, 1f))
    val w = amp * VideoEnhanceParams.computeCasPeak(VideoSharpenMode.Standard.sharpness, 1f)
    val sharpL = (le + (lb + ld + lf + lh) * w) / (1f + 4f * w)
    val rawDelta = sharpL - le
    val minCh = min(e[0], min(e[1], e[2]))
    val maxCh = max(e[0], max(e[1], e[2]))
    val delta = rawDelta.coerceIn(-minCh, 1f - maxCh)
    val out = floatArrayOf(e[0] + delta, e[1] + delta, e[2] + delta)

    val yIn = luma(e)
    val yOut = luma(out)
    assertTrue("Edge should be sharpened", abs(yOut - yIn) > 0.01f)
    // Cb (B - Y') and Cr (R - Y') must remain invariant to floating-point precision.
    assertEquals(e[0] - yIn, out[0] - yOut, 1e-5f)
    assertEquals(e[2] - yIn, out[2] - yOut, 1e-5f)
  }

  @Test
  fun splitGlShadersDeclareAndUseRequiredUniformsAndSafetyLimits() {
    assertTrue(VideoEnhanceGlEffect.FRAGMENT_SHADER_PASSTHROUGH.contains("uTexSampler"))

    val deband = VideoEnhanceGlEffect.FRAGMENT_SHADER_DEBAND
    assertTrue(deband.contains("uTexelSize"))
    assertTrue(deband.contains("uDebandRadius"))
    assertTrue(deband.contains("uDebandThreshold"))
    // Pixel-space 90-degree rotation occurs before multiplying by uTexelSize (aspect-ratio safe).
    assertTrue(deband.contains("vec2(-px.y, px.x) * uTexelSize"))

    val cas = VideoEnhanceGlEffect.FRAGMENT_SHADER_CAS
    assertTrue(cas.contains("uPeak"))
    assertTrue(cas.contains("uNoiseFloor"))
    assertTrue(cas.contains("vec3(0.2126, 0.7152, 0.0722)"))
    assertTrue(cas.contains("vCoordB"))
    assertTrue(VideoEnhanceGlEffect.VERTEX_SHADER_CROSS.contains("uTexelSize"))

    val rcas = VideoEnhanceGlEffect.FRAGMENT_SHADER_RCAS
    assertTrue(rcas.contains("uSharp"))
    assertTrue(rcas.contains("uNoiseFloor"))
    assertTrue(rcas.contains("-0.1875"))
    assertTrue(rcas.contains("1.0 - 0.5 * nz"))
    assertTrue(rcas.contains("vCoordB"))

    // User-facing label accurately reflects RCAS sharpening while preserving enum name for prefs compatibility.
    assertEquals("Fsr", VideoSharpenMode.Fsr.name)
    assertEquals("FSR锐化", VideoSharpenMode.Fsr.label)
  }
}
