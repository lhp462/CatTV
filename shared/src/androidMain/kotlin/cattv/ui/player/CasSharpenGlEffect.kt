package cattv.ui.player

import android.content.Context
import android.opengl.GLES20
import androidx.annotation.OptIn
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram

/**
 * Ultra-lean single-pass, strictly 5-tap GPU video enhancement [GlEffect] for Media3 [ExoPlayer].
 *
 * Every active mode uses at most 5 texture fetches and zero FBO ping-pong so even budget TV GPUs
 * (Mali-G31 MP2 on Amlogic S905X4) sustain smooth 1080p playback whenever opted-in (`Off` stays default zero-copy):
 * - Mode 1 (`Deband` / 去色带): 5-tap diagonal flat-gradient debanding + interleaved-gradient dither.
 * - Mode 2 (`Standard` / 标准锐化): 5-tap AMD FidelityFX CAS + subtle shadow dither.
 * - Mode 3 (`Fsr` / FSR超分): 5-tap AMD FidelityFX FSR1 RCAS (Robust Contrast Adaptive Sharpening) with
 *   fast luma-driven anti-ringing clamp & compression noise gate.
 */
@OptIn(UnstableApi::class)
internal class CasSharpenGlEffect(
  initialModeId: Int,
  initialSharpness: Float,
) : GlEffect {

  private data class EnhanceConfig(
    val modeId: Int,
    val sharpness: Float,
  )

  @Volatile
  private var config: EnhanceConfig = EnhanceConfig(
    modeId = initialModeId,
    sharpness = initialSharpness.coerceIn(0f, 1f),
  )

  fun updateConfig(modeId: Int, sharpness: Float) {
    val clamped = sharpness.coerceIn(0f, 1f)
    val current = config
    if (current.modeId != modeId || current.sharpness != clamped) {
      config = EnhanceConfig(modeId = modeId, sharpness = clamped)
    }
  }

  override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
    return VideoEnhanceShaderProgram(
      useHdr = useHdr,
      configProvider = { config },
    )
  }

  override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = false

  private class VideoEnhanceShaderProgram(
    private val useHdr: Boolean,
    private val configProvider: () -> EnhanceConfig,
  ) : BaseGlShaderProgram(useHdr, /* texturePoolCapacity = */ if (useHdr) 1 else 2) {

    private val glProgram: GlProgram
    private val texelSizeUniform = floatArrayOf(1f / 1920f, 1f / 1080f)

    init {
      try {
        glProgram = GlProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        glProgram.setBufferAttribute(
          "aFramePosition",
          GlUtil.getNormalizedCoordinateBounds(),
          GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
        )
      } catch (e: GlUtil.GlException) {
        throw VideoFrameProcessingException(e)
      }
    }

    override fun shouldClearTextureBuffer(): Boolean = false

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
      texelSizeUniform[0] = 1f / inputWidth.coerceAtLeast(1).toFloat()
      texelSizeUniform[1] = 1f / inputHeight.coerceAtLeast(1).toFloat()
      return Size(inputWidth, inputHeight)
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
      try {
        glProgram.use()
        glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, /* texUnitIndex = */ 0)
        glProgram.setFloatsUniform("uTexelSize", texelSizeUniform)
        // Bypass SDR [0, 1] sharpening on HDR FP16/PQ inputs so highlights are never clipped/overexposed.
        val cfg = configProvider()
        val effectiveMode = if (useHdr) 0 else cfg.modeId
        val s = cfg.sharpness
        val shaderParam = when (effectiveMode) {
          2 -> -1f / (8f - 3f * s) // CAS peak = -1.0 / mix(8.0, 5.0, s)
          3 -> -0.14f - 0.08f * s  // FSR1 RCAS limit = mix(-0.14, -0.22, s)
          else -> 0f
        }
        glProgram.setFloatUniform("uMode", effectiveMode.toFloat())
        glProgram.setFloatUniform("uParam", shaderParam)
        glProgram.bindAttributesAndUniforms()
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GlUtil.checkGlError()
      } catch (e: GlUtil.GlException) {
        throw VideoFrameProcessingException(e, presentationTimeUs)
      }
    }

    override fun release() {
      var releaseError: VideoFrameProcessingException? = null
      try {
        super.release()
      } catch (e: VideoFrameProcessingException) {
        releaseError = e
      } finally {
        try {
          glProgram.delete()
        } catch (e: GlUtil.GlException) {
          if (releaseError == null) {
            releaseError = VideoFrameProcessingException(e)
          } else {
            releaseError.addSuppressed(e)
          }
        }
      }
      if (releaseError != null) {
        throw releaseError
      }
    }

    private companion object {
      private const val VERTEX_SHADER = """
        attribute vec4 aFramePosition;
        varying highp vec2 vTexSamplingCoord;
        void main() {
          gl_Position = aFramePosition;
          vTexSamplingCoord = vec2(aFramePosition.x * 0.5 + 0.5, aFramePosition.y * 0.5 + 0.5);
        }
      """

      private const val FRAGMENT_SHADER = """
        precision mediump float;
        uniform sampler2D uTexSampler;
        uniform highp vec2 uTexelSize;
        uniform float uMode;
        uniform float uParam;
        varying highp vec2 vTexSamplingCoord;

        // AMD FSR1 fast approximate luma (2x cheaper ALU than full Rec.709 dot)
        float fastLuma(vec3 c) {
          return 0.5 * c.g + 0.25 * (c.r + c.b);
        }

        float ditherNoise(highp vec2 fragCoord) {
          highp vec2 magic = vec2(0.06711056, 0.00583715);
          highp float n = fract(52.9829189 * fract(dot(fragCoord, magic)));
          return (n - 0.5) / 255.0;
        }

        void main() {
          vec4 centerSample = texture2D(uTexSampler, vTexSamplingCoord);
          vec3 e = centerSample.rgb;
          if (uMode < 0.5) {
            gl_FragColor = centerSample;
            return;
          }

          // Mode 1: 5-tap Deband + Ordered Dither (eliminates 8-bit dark contour banding)
          if (uMode < 1.5) {
            highp vec2 stepDiag = uTexelSize * 1.75;
            vec3 d0 = texture2D(uTexSampler, vTexSamplingCoord - stepDiag).rgb;
            vec3 d1 = texture2D(uTexSampler, vTexSamplingCoord + vec2( stepDiag.x, -stepDiag.y)).rgb;
            vec3 d2 = texture2D(uTexSampler, vTexSamplingCoord + vec2(-stepDiag.x,  stepDiag.y)).rgb;
            vec3 d3 = texture2D(uTexSampler, vTexSamplingCoord + stepDiag).rgb;
            vec3 avg = (d0 + d1 + d2 + d3) * 0.25;
            vec3 diff = abs(e - avg);
            float maxDiff = max(diff.r, max(diff.g, diff.b));
            float blendWeight = 1.0 - smoothstep(0.012, 0.036, maxDiff);
            float darkWeight = mix(1.0, 0.55, smoothstep(0.08, 0.45, fastLuma(e)));
            vec3 outRgb = clamp(mix(e, avg, blendWeight * darkWeight * 0.85) + ditherNoise(gl_FragCoord.xy) * 1.35, 0.0, 1.0);
            gl_FragColor = vec4(outRgb, centerSample.a);
            return;
          }

          // Shared 5-tap cross neighborhood for both Mode 2 (CAS) and Mode 3 (FSR1 RCAS)
          highp vec2 offX = vec2(uTexelSize.x, 0.0);
          highp vec2 offY = vec2(0.0, uTexelSize.y);
          vec3 b = texture2D(uTexSampler, vTexSamplingCoord - offY).rgb;
          vec3 d = texture2D(uTexSampler, vTexSamplingCoord - offX).rgb;
          vec3 f = texture2D(uTexSampler, vTexSamplingCoord + offX).rgb;
          vec3 h = texture2D(uTexSampler, vTexSamplingCoord + offY).rgb;

          // Mode 2: 5-tap AMD FidelityFX CAS (uParam = precomputed peak)
          if (uMode < 2.5) {
            vec3 mn = min(min(min(d, e), min(f, b)), h);
            vec3 mx = max(max(max(d, e), max(f, b)), h);
            vec3 rcpM = 1.0 / max(mx, vec3(0.0001));
            vec3 amp = sqrt(clamp(min(mn, 1.0 - mx) * rcpM, 0.0, 1.0));
            vec3 w = amp * uParam;
            vec3 outRgb = clamp((e + (b + d + f + h) * w) / (1.0 + 4.0 * w), 0.0, 1.0);
            gl_FragColor = vec4(outRgb, centerSample.a);
            return;
          }

          // Mode 3: Official 5-tap AMD FSR1 RCAS (Robust Contrast Adaptive Sharpening) with noise gate
          // (uParam = precomputed rcasLimit)
          float lb = fastLuma(b);
          float ld = fastLuma(d);
          float le = fastLuma(e);
          float lf = fastLuma(f);
          float lh = fastLuma(h);

          float mn4 = min(min(lb, ld), min(lf, lh));
          float mx4 = max(max(lb, ld), max(lf, lh));
          float lMn = min(mn4, le);
          float lMx = max(mx4, le);

          float hitMin = lMn / max(4.0 * mx4, 0.0001);
          float hitMax = (1.0 - lMx) / min(4.0 * mn4 - 4.0, -0.0001);
          float lobe = max(-hitMin, hitMax);
          float noiseGate = smoothstep(0.016, 0.060, lMx - lMn);
          float w = clamp(lobe, uParam, 0.0) * noiseGate;

          // Official AMD FSR1 RCAS relies on hitMin/hitMax/uParam for anti-ringing; clamping to [mnRgb, mxRgb]
          // mathematically erases all edge sharpening on local extrema (where w <= 0 pushes outside [mn, mx]).
          vec3 sharpened = (e + (b + d + f + h) * w) / (1.0 + 4.0 * w);
          vec3 outRgb = clamp(sharpened, 0.0, 1.0);
          gl_FragColor = vec4(outRgb, centerSample.a);
        }
      """
    }
  }
}
