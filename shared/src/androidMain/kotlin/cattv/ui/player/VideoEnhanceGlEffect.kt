package cattv.ui.player

import android.content.Context
import android.opengl.GLES20
import android.os.Build
import androidx.annotation.OptIn
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Single-pass, strictly <=5-tap GPU video enhancement [GlEffect] for Media3 [ExoPlayer].
 *
 * Designed for sustained real-time throughput on budget TV GPUs (e.g. Mali-G31 MP2 on Amlogic S905X4):
 * - Split specialized GLES 2.0 programs compiled lazily per mode (minimal register pressure, zero mode branching).
 * - Cached native uniform/attribute handles and direct `GLES20` calls with zero per-frame `glGetError()` stalls.
 * - Cross-neighborhood UVs (`CAS` / `RCAS`) computed in the vertex shader so all 5 texture taps are independent
 *   (non-dependent) reads that Mali/Adreno texture units prefetch in parallel.
 * - Modes:
 *   - Mode 0 (`Off` / HDR passthrough safety): 1-tap passthrough.
 *   - Mode 1 (`Deband` / 去色带): 5-tap wide-radius randomized isotropic bilateral debanding + flat-area TPDF dither.
 *   - Mode 2 (`Standard` / 标准锐化): 5-tap Rec.709 luma-only AMD FidelityFX CAS (preserves 4:2:0 chroma & hue
 *     via per-channel headroom clamping) + bitrate-adaptive noise floor + shadow-gated TPDF dither.
 *   - Mode 3 (`Fsr` / FSR锐化): 5-tap official AMD FidelityFX FSR1 RCAS with highp per-channel anti-ringing
 *     limiters, hard `-0.1875` safety limit decoupled from sharpness, AMD impulse denoise (`nz`),
 *     bitrate-adaptive compression floor, and shadow-gated TPDF dither.
 */
@OptIn(UnstableApi::class)
internal class VideoEnhanceGlEffect(
  initialModeId: Int,
  initialSharpness: Float,
) : GlEffect {

  private data class EnhanceConfig(
    val modeId: Int,
    val sharpness: Float,
    val adaptive: VideoEnhanceAdaptiveParams,
  )

  @Volatile
  private var config: EnhanceConfig = EnhanceConfig(
    modeId = initialModeId.coerceIn(MODE_PASSTHROUGH, MODE_RCAS),
    sharpness = initialSharpness.coerceIn(0f, 1f),
    adaptive = VideoEnhanceAdaptiveParams(),
  )

  fun updateConfig(modeId: Int, sharpness: Float) {
    val clampedMode = modeId.coerceIn(MODE_PASSTHROUGH, MODE_RCAS)
    val clampedSharpness = sharpness.coerceIn(0f, 1f)
    val current = config
    if (current.modeId != clampedMode || current.sharpness != clampedSharpness) {
      config = current.copy(modeId = clampedMode, sharpness = clampedSharpness)
    }
  }

  fun updateAdaptiveParams(adaptive: VideoEnhanceAdaptiveParams) {
    val current = config
    if (current.adaptive != adaptive) {
      config = current.copy(adaptive = adaptive)
    }
  }

  override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
    return VideoEnhanceShaderProgram(
      useHdr = useHdr,
      configProvider = { config },
    )
  }

  override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = false

  private class CompiledProgram(
    val programId: Int,
    val aFramePositionLoc: Int,
    val uTexSamplerLoc: Int,
    val uTexelSizeLoc: Int,
    val uPrimaryLoc: Int,
    val uSecondaryLoc: Int,
  )

  private class VideoEnhanceShaderProgram(
    private val useHdr: Boolean,
    private val configProvider: () -> EnhanceConfig,
  ) : BaseGlShaderProgram(useHdr, /* texturePoolCapacity = */ if (useHdr) 1 else 2) {

    private val programs = arrayOfNulls<CompiledProgram>(PROGRAM_COUNT)
    private var texelSizeX: Float = 1f / 1920f
    private var texelSizeY: Float = 1f / 1080f
    private var debandRadiusPx: Float = VideoEnhanceParams.computeDebandRadiusPx(1080)

    override fun shouldClearTextureBuffer(): Boolean = false

    override fun configure(inputWidth: Int, inputHeight: Int): Size {
      val safeW = inputWidth.coerceAtLeast(1)
      val safeH = inputHeight.coerceAtLeast(1)
      texelSizeX = 1f / safeW.toFloat()
      texelSizeY = 1f / safeH.toFloat()
      debandRadiusPx = VideoEnhanceParams.computeDebandRadiusPx(safeH)
      return Size(inputWidth, inputHeight)
    }

    private fun getOrCreateProgram(modeIndex: Int): CompiledProgram {
      val idx = modeIndex.coerceIn(MODE_PASSTHROUGH, MODE_RCAS)
      programs[idx]?.let { return it }
      val vertexSource = when (idx) {
        MODE_CAS, MODE_RCAS -> VERTEX_SHADER_CROSS
        else -> VERTEX_SHADER_SIMPLE
      }
      val fragmentSource = when (idx) {
        MODE_DEBAND -> FRAGMENT_SHADER_DEBAND
        MODE_CAS -> FRAGMENT_SHADER_CAS
        MODE_RCAS -> FRAGMENT_SHADER_RCAS
        else -> FRAGMENT_SHADER_PASSTHROUGH
      }
      val programId = compileAndLinkProgram(vertexSource, fragmentSource)
      val primaryName = when (idx) {
        MODE_DEBAND -> "uDebandRadius"
        MODE_CAS -> "uPeak"
        MODE_RCAS -> "uSharp"
        else -> null
      }
      val secondaryName = when (idx) {
        MODE_DEBAND -> "uDebandThreshold"
        MODE_CAS, MODE_RCAS -> "uNoiseFloor"
        else -> null
      }
      val compiled = CompiledProgram(
        programId = programId,
        aFramePositionLoc = GLES20.glGetAttribLocation(programId, "aFramePosition"),
        uTexSamplerLoc = GLES20.glGetUniformLocation(programId, "uTexSampler"),
        uTexelSizeLoc = if (idx == MODE_PASSTHROUGH) -1 else GLES20.glGetUniformLocation(programId, "uTexelSize"),
        uPrimaryLoc = if (primaryName != null) GLES20.glGetUniformLocation(programId, primaryName) else -1,
        uSecondaryLoc = if (secondaryName != null) GLES20.glGetUniformLocation(programId, secondaryName) else -1,
      )
      GlUtil.checkGlError()
      programs[idx] = compiled
      return compiled
    }

    override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
      try {
        val cfg = configProvider()
        // Safety guard: bypass SDR [0, 1] processing if Media3 ever runs this shader on FP16/PQ HDR.
        val effectiveMode = if (useHdr) MODE_PASSTHROUGH else cfg.modeId
        val prog = getOrCreateProgram(effectiveMode)

        GLES20.glUseProgram(prog.programId)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, inputTexId)
        GLES20.glUniform1i(prog.uTexSamplerLoc, 0)

        when (effectiveMode) {
          MODE_DEBAND -> {
            val threshold = VideoEnhanceParams.computeDebandThreshold(
              modeStrength = cfg.sharpness,
              debandStrengthScale = cfg.adaptive.debandStrengthScale,
            )
            GLES20.glUniform2f(prog.uTexelSizeLoc, texelSizeX, texelSizeY)
            GLES20.glUniform1f(prog.uPrimaryLoc, debandRadiusPx)
            GLES20.glUniform1f(prog.uSecondaryLoc, threshold)
          }

          MODE_CAS -> {
            val peak = VideoEnhanceParams.computeCasPeak(
              baseSharpness = cfg.sharpness,
              sharpnessScale = cfg.adaptive.sharpnessScale,
            )
            GLES20.glUniform2f(prog.uTexelSizeLoc, texelSizeX, texelSizeY)
            GLES20.glUniform1f(prog.uPrimaryLoc, peak)
            GLES20.glUniform1f(prog.uSecondaryLoc, cfg.adaptive.noiseFloor)
          }

          MODE_RCAS -> {
            val sharp = VideoEnhanceParams.computeRcasSharpness(
              baseSharpness = cfg.sharpness,
              sharpnessScale = cfg.adaptive.sharpnessScale,
            )
            GLES20.glUniform2f(prog.uTexelSizeLoc, texelSizeX, texelSizeY)
            GLES20.glUniform1f(prog.uPrimaryLoc, sharp)
            GLES20.glUniform1f(prog.uSecondaryLoc, cfg.adaptive.noiseFloor)
          }

          else -> Unit
        }

        // Unbind any upstream VBO before binding client-side NDC quad vertices (matches Media3 GlProgram).
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
        GLES20.glEnableVertexAttribArray(prog.aFramePositionLoc)
        GLES20.glVertexAttribPointer(
          prog.aFramePositionLoc,
          /* size = */ 4,
          GLES20.GL_FLOAT,
          /* normalized = */ false,
          /* stride = */ 0,
          QUAD_VERTEX_BUFFER,
        )
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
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
        for (i in programs.indices) {
          val p = programs[i] ?: continue
          programs[i] = null
          // Matches Media3 GlProgram workaround for API 28 driver bugs in glDeleteProgram.
          if (Build.VERSION.SDK_INT != Build.VERSION_CODES.P) {
            GLES20.glDeleteProgram(p.programId)
          }
        }
      }
      if (releaseError != null) {
        throw releaseError
      }
    }
  }

  internal companion object {
    const val MODE_PASSTHROUGH = 0
    const val MODE_DEBAND = 1
    const val MODE_CAS = 2
    const val MODE_RCAS = 3
    private const val PROGRAM_COUNT = 4

    private val QUAD_VERTEX_BUFFER: FloatBuffer = ByteBuffer
      .allocateDirect(16 * 4)
      .order(ByteOrder.nativeOrder())
      .asFloatBuffer()
      .apply {
        put(
          floatArrayOf(
            -1.0f, -1.0f, 0.0f, 1.0f,
            1.0f, -1.0f, 0.0f, 1.0f,
            -1.0f, 1.0f, 0.0f, 1.0f,
            1.0f, 1.0f, 0.0f, 1.0f,
          ),
        )
        position(0)
      }

    @Throws(GlUtil.GlException::class)
    private fun compileAndLinkProgram(vertexSource: String, fragmentSource: String): Int {
      val programId = GLES20.glCreateProgram()
      GlUtil.checkGlError()
      val vertId = compileShader(GLES20.GL_VERTEX_SHADER, vertexSource)
      val fragId = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
      GLES20.glAttachShader(programId, vertId)
      GLES20.glAttachShader(programId, fragId)
      GLES20.glLinkProgram(programId)
      val linkStatus = IntArray(1)
      GLES20.glGetProgramiv(programId, GLES20.GL_LINK_STATUS, linkStatus, 0)
      val linkLog = if (linkStatus[0] != GLES20.GL_TRUE) GLES20.glGetProgramInfoLog(programId) else null
      GLES20.glDeleteShader(vertId)
      GLES20.glDeleteShader(fragId)
      if (linkStatus[0] != GLES20.GL_TRUE) {
        GLES20.glDeleteProgram(programId)
        GlUtil.checkGlException(false, "Unable to link shader program: $linkLog")
      }
      GlUtil.checkGlError()
      return programId
    }

    @Throws(GlUtil.GlException::class)
    private fun compileShader(type: Int, source: String): Int {
      val shaderId = GLES20.glCreateShader(type)
      GLES20.glShaderSource(shaderId, source)
      GLES20.glCompileShader(shaderId)
      val status = IntArray(1)
      GLES20.glGetShaderiv(shaderId, GLES20.GL_COMPILE_STATUS, status, 0)
      if (status[0] != GLES20.GL_TRUE) {
        val log = GLES20.glGetShaderInfoLog(shaderId)
        GLES20.glDeleteShader(shaderId)
        GlUtil.checkGlException(false, "Unable to compile shader (type=$type): $log")
      }
      return shaderId
    }

    const val VERTEX_SHADER_SIMPLE = """
      attribute vec4 aFramePosition;
      varying highp vec2 vTexSamplingCoord;
      void main() {
        gl_Position = aFramePosition;
        vTexSamplingCoord = vec2(aFramePosition.x * 0.5 + 0.5, aFramePosition.y * 0.5 + 0.5);
      }
    """

    /**
     * Precomputes the 4 cross-neighbor UVs per vertex so CAS & RCAS issue 5 independent
     * (non-dependent) texture fetches that Mali/Adreno prefetch in parallel.
     */
    const val VERTEX_SHADER_CROSS = """
      attribute vec4 aFramePosition;
      uniform highp vec2 uTexelSize;
      varying highp vec2 vTexSamplingCoord;
      varying highp vec2 vCoordB;
      varying highp vec2 vCoordD;
      varying highp vec2 vCoordF;
      varying highp vec2 vCoordH;
      void main() {
        gl_Position = aFramePosition;
        highp vec2 uv = vec2(aFramePosition.x * 0.5 + 0.5, aFramePosition.y * 0.5 + 0.5);
        vTexSamplingCoord = uv;
        vCoordB = uv - vec2(0.0, uTexelSize.y);
        vCoordD = uv - vec2(uTexelSize.x, 0.0);
        vCoordF = uv + vec2(uTexelSize.x, 0.0);
        vCoordH = uv + vec2(0.0, uTexelSize.y);
      }
    """

    const val FRAGMENT_SHADER_PASSTHROUGH = """
      precision mediump float;
      uniform sampler2D uTexSampler;
      varying highp vec2 vTexSamplingCoord;
      void main() {
        gl_FragColor = texture2D(uTexSampler, vTexSamplingCoord);
      }
    """

    const val FRAGMENT_SHADER_DEBAND = """
      precision mediump float;
      uniform sampler2D uTexSampler;
      uniform highp vec2 uTexelSize;
      uniform highp float uDebandRadius;
      uniform float uDebandThreshold;
      varying highp vec2 vTexSamplingCoord;

      float rec709Luma(vec3 c) {
        return dot(c, vec3(0.2126, 0.7152, 0.0722));
      }

      void main() {
        vec4 centerSample = texture2D(uTexSampler, vTexSamplingCoord);
        vec3 e = centerSample.rgb;

        // Two decorrelated orthogonal IGN spatial hashes in [0, 1) produce a trig-free isotropic
        // 2D offset vector (zero per-pixel sin/cos overhead on Mali-G31 MP2).
        highp vec2 fc = gl_FragCoord.xy;
        highp float hash1 = fract(52.9829189 * fract(dot(fc, vec2(0.06711056, 0.00583715))));
        highp float hash2 = fract(52.9829189 * fract(dot(fc, vec2(0.00583715, 0.06711056))));

        // Rotate 90 degrees in pixel space before scaling by uTexelSize so offsets stay isotropic.
        highp vec2 px = (vec2(hash1, hash2) * 2.0 - 1.0) * uDebandRadius;
        highp vec2 o1 = px * uTexelSize;
        highp vec2 o2 = vec2(-px.y, px.x) * uTexelSize;

        vec3 s0 = texture2D(uTexSampler, clamp(vTexSamplingCoord + o1, 0.0, 1.0)).rgb;
        vec3 s1 = texture2D(uTexSampler, clamp(vTexSamplingCoord - o1, 0.0, 1.0)).rgb;
        vec3 s2 = texture2D(uTexSampler, clamp(vTexSamplingCoord + o2, 0.0, 1.0)).rgb;
        vec3 s3 = texture2D(uTexSampler, clamp(vTexSamplingCoord - o2, 0.0, 1.0)).rgb;

        // Stronger tolerance in dark gamma shadows where 8-bit contour steps are widest;
        // tighter tolerance in bright highlights to preserve fine detail.
        float t = uDebandThreshold * mix(1.25, 0.72, clamp((rec709Luma(e) - 0.08) * 2.70, 0.0, 1.0));
        float tHi = t * 1.5;
        float invSpan = 1.0 / max(t, 0.001);

        vec3 d0 = abs(s0 - e);
        vec3 d1 = abs(s1 - e);
        vec3 d2 = abs(s2 - e);
        vec3 d3 = abs(s3 - e);

        float w0 = clamp((tHi - max(d0.r, max(d0.g, d0.b))) * invSpan, 0.0, 1.0);
        float w1 = clamp((tHi - max(d1.r, max(d1.g, d1.b))) * invSpan, 0.0, 1.0);
        float w2 = clamp((tHi - max(d2.r, max(d2.g, d2.b))) * invSpan, 0.0, 1.0);
        float w3 = clamp((tHi - max(d3.r, max(d3.g, d3.b))) * invSpan, 0.0, 1.0);

        float wSum = w0 + w1 + w2 + w3;
        vec3 avg = (e + s0 * w0 + s1 * w1 + s2 * w2 + s3 * w3) / (1.0 + wSum);

        // Flat-area-only zero-mean TPDF dither (golden-ratio phase-shifted from sampling hashes).
        float blendAmount = wSum / (1.0 + wSum);
        float tpdf = fract(hash1 + 0.381966) - fract(hash2 + 0.618034);
        vec3 outRgb = clamp(avg + (tpdf / 255.0) * blendAmount, 0.0, 1.0);
        gl_FragColor = vec4(outRgb, centerSample.a);
      }
    """

    const val FRAGMENT_SHADER_CAS = """
      precision mediump float;
      uniform sampler2D uTexSampler;
      uniform float uPeak;
      uniform float uNoiseFloor;
      varying highp vec2 vTexSamplingCoord;
      varying highp vec2 vCoordB;
      varying highp vec2 vCoordD;
      varying highp vec2 vCoordF;
      varying highp vec2 vCoordH;

      float rec709Luma(vec3 c) {
        return dot(c, vec3(0.2126, 0.7152, 0.0722));
      }

      void main() {
        vec4 centerSample = texture2D(uTexSampler, vTexSamplingCoord);
        vec3 e = centerSample.rgb;
        vec3 b = texture2D(uTexSampler, vCoordB).rgb;
        vec3 d = texture2D(uTexSampler, vCoordD).rgb;
        vec3 f = texture2D(uTexSampler, vCoordF).rgb;
        vec3 h = texture2D(uTexSampler, vCoordH).rgb;

        // Luma-only AMD FidelityFX CAS: leaves 4:2:0 Cb/Cr chroma unchanged (zero color ringing)
        // and runs ~3x fewer ALU ops than per-channel RGB CAS.
        float lb = rec709Luma(b);
        float ld = rec709Luma(d);
        float le = rec709Luma(e);
        float lf = rec709Luma(f);
        float lh = rec709Luma(h);

        float mn = min(min(min(ld, le), min(lf, lb)), lh);
        float mx = max(max(max(ld, le), max(lf, lb)), lh);
        float amp = sqrt(clamp(min(mn, 1.0 - mx) / max(mx, 0.0005), 0.0, 1.0));
        float noiseGate = smoothstep(uNoiseFloor, uNoiseFloor * 3.0, mx - mn);
        float w = amp * uPeak * noiseGate;

        float sharpL = (le + (lb + ld + lf + lh) * w) / (1.0 + 4.0 * w);
        float delta = sharpL - le;

        // Headroom clamp prevents individual R/G/B clipping so hue stays locked on saturated edges.
        float minCh = min(e.r, min(e.g, e.b));
        float maxCh = max(e.r, max(e.g, e.b));
        delta = clamp(delta, -minCh, 1.0 - maxCh);

        // Shadow-gated TPDF dither: coherent bright tiles skip highp IGN hash completely.
        float shadowDither = 0.0;
        if (le < 0.28) {
          highp vec2 fc = gl_FragCoord.xy;
          highp float h1 = fract(52.9829189 * fract(dot(fc, vec2(0.06711056, 0.00583715))));
          highp float h2 = fract(52.9829189 * fract(dot(fc, vec2(0.00583715, 0.06711056))));
          shadowDither = ((h1 - h2) * (0.65 / 255.0)) * (1.0 - smoothstep(0.06, 0.28, le));
        }

        vec3 outRgb = clamp(e + delta + shadowDither, 0.0, 1.0);
        gl_FragColor = vec4(outRgb, centerSample.a);
      }
    """

    const val FRAGMENT_SHADER_RCAS = """
      precision mediump float;
      uniform sampler2D uTexSampler;
      uniform float uSharp;
      uniform float uNoiseFloor;
      varying highp vec2 vTexSamplingCoord;
      varying highp vec2 vCoordB;
      varying highp vec2 vCoordD;
      varying highp vec2 vCoordF;
      varying highp vec2 vCoordH;

      float rec709Luma(vec3 c) {
        return dot(c, vec3(0.2126, 0.7152, 0.0722));
      }

      void main() {
        vec4 centerSample = texture2D(uTexSampler, vTexSamplingCoord);
        vec3 e = centerSample.rgb;
        vec3 b = texture2D(uTexSampler, vCoordB).rgb;
        vec3 d = texture2D(uTexSampler, vCoordD).rgb;
        vec3 f = texture2D(uTexSampler, vCoordF).rgb;
        vec3 h = texture2D(uTexSampler, vCoordH).rgb;

        // Official AMD FSR1 RCAS per-channel anti-ringing limiters in FP16-safe mediump (2x ALU
        // throughput on Mali-G31 Bifrost; 0.001 floor is 16x above FP16 min normal -> zero NaN/Inf).
        vec3 mn4 = min(min(b, d), min(f, h));
        vec3 mx4 = max(max(b, d), max(f, h));
        vec3 hitMin = min(mn4, e) / max(4.0 * mx4, vec3(0.001));
        vec3 hitMax = (1.0 - max(mx4, e)) / min(4.0 * mn4 - 4.0, vec3(-0.001));
        vec3 lobeC = max(-hitMin, hitMax);
        // Hard AMD FSR_RCAS_LIMIT (0.25 - 1/16 = 0.1875) decoupled from sharpness multiplier uSharp.
        float lobe = max(-0.1875, min(max(lobeC.r, max(lobeC.g, lobeC.b)), 0.0)) * uSharp;

        // Official AMD FSR_RCAS_DENOISE attenuates isolated impulse noise while preserving subtle
        // real details, combined with a gentle bitrate-adaptive 8-bit compression floor.
        float lb = rec709Luma(b);
        float ld = rec709Luma(d);
        float le = rec709Luma(e);
        float lf = rec709Luma(f);
        float lh = rec709Luma(h);
        float lMn = min(min(min(lb, ld), min(lf, lh)), le);
        float lMx = max(max(max(lb, ld), max(lf, lh)), le);
        float lRange = lMx - lMn;
        float nz = clamp(abs(0.25 * (lb + ld + lf + lh) - le) / max(lRange, 0.001), 0.0, 1.0);
        float noiseGate = clamp((lRange - uNoiseFloor) / max(uNoiseFloor * 2.0, 0.001), 0.0, 1.0);
        float w = lobe * (1.0 - 0.5 * nz) * noiseGate;

        // w >= -0.1875 guarantees 1.0 + 4.0 * w >= 0.25 (zero singularity / noise blow-up).
        vec3 sharpened = (e + (b + d + f + h) * w) / (1.0 + 4.0 * w);

        float shadowDither = 0.0;
        if (le < 0.28) {
          highp vec2 fc = gl_FragCoord.xy;
          highp float h1 = fract(52.9829189 * fract(dot(fc, vec2(0.06711056, 0.00583715))));
          highp float h2 = fract(52.9829189 * fract(dot(fc, vec2(0.00583715, 0.06711056))));
          shadowDither = ((h1 - h2) * (0.55 / 255.0)) * (1.0 - smoothstep(0.06, 0.28, le));
        }

        vec3 outRgb = clamp(sharpened + shadowDither, 0.0, 1.0);
        gl_FragColor = vec4(outRgb, centerSample.a);
      }
    """
  }
}
