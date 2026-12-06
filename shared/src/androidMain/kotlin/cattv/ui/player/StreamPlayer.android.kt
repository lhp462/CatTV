package cattv.ui.player

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.graphics.Color as AndroidColor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.view.Gravity
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecDecoderException
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.video.MediaCodecVideoDecoderException
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.PlaybackVideoGraphWrapper
import androidx.media3.exoplayer.video.VideoFrameReleaseControl
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.media3.exoplayer.video.VideoSink
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorsFactory
import coil.Coil
import cattv.net.CdnHealthTracker
import cattv.net.SharedOkHttp
import cattv.ui.system.DeviceMediaCapabilities
import cattv.ui.system.DeviceMemoryTier
import cattv.ui.system.LocalDeviceProfile
import cattv.ui.system.deviceMemoryTier
import cattv.ui.system.isSystemAndroidTv
import cattv.util.AppLog
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import okhttp3.Call

private tailrec fun Context.findLifecycleOwner(): LifecycleOwner? = when (this) {
  is LifecycleOwner -> this
  is ContextWrapper -> baseContext.findLifecycleOwner()
  else -> null
}

private tailrec fun Context.findHostActivity(): Activity? = when (this) {
  is Activity -> this
  is ContextWrapper -> baseContext.findHostActivity()
  else -> null
}

/**
 * Cross-device MediaCodec selector:
 * - Normal mode: deprioritizes vendor Dolby Vision decoders (e.g. `OMX.MS.AVC.DOLBY_VISION.Decoder`,
 *   `OMX.MS.AV1.DOLBY_VISION.Decoder` on TCL/FFALCON/Hisense/Sony MTK TVs) for regular SDR live streams.
 * - Software-safe mode (`preferSoftwareVideo = true`): prioritizes system software video decoders
 *   (`c2.android.*` / `OMX.google.*`) to rescue boxes whose vendor OMX decoders produce green/black screens.
 */
@OptIn(UnstableApi::class)
private class CatTvMediaCodecSelector(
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
private class CatTvVideoRenderer(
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

@OptIn(UnstableApi::class)
private class CatTvRenderersFactory(
  context: Context,
  private val colorSafeActive: Boolean,
  private val sharpenPipelineActive: Boolean,
  private val softwareDecodeActive: Boolean,
) : DefaultRenderersFactory(context) {
  override fun buildVideoRenderers(
    context: Context,
    extensionRendererMode: Int,
    mediaCodecSelector: MediaCodecSelector,
    enableDecoderFallback: Boolean,
    eventHandler: Handler,
    eventListener: VideoRendererEventListener,
    allowedVideoJoiningTimeMs: Long,
    out: ArrayList<Renderer>,
  ) {
    out.add(
      CatTvVideoRenderer(
        context = context,
        codecAdapterFactory = codecAdapterFactory,
        mediaCodecSelector = mediaCodecSelector,
        allowedJoiningTimeMs = allowedVideoJoiningTimeMs,
        enableDecoderFallback = enableDecoderFallback,
        eventHandler = eventHandler,
        eventListener = eventListener,
        maxDroppedFramesToNotify = MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY,
        colorSafeActive = colorSafeActive,
        sharpenPipelineActive = sharpenPipelineActive,
        softwareDecodeActive = softwareDecodeActive,
      ),
    )
  }
}

@OptIn(UnstableApi::class)
private class ByteCounterTransferListener : TransferListener {
  private companion object {
    private const val MAX_TRACKED_INITS = 32
    private const val STALE_INIT_MS = 30_000L
  }

  val totalBytes = AtomicLong(0L)
  private val initTimes = ConcurrentHashMap<DataSpec, Long>()

  fun reset() {
    totalBytes.set(0L)
    initTimes.clear()
  }

  override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
    if (!isNetwork || source is SeamlessFlvRelayDataSource) return
    val now = SystemClock.elapsedRealtime()
    if (initTimes.size >= MAX_TRACKED_INITS) {
      val iter = initTimes.entries.iterator()
      while (iter.hasNext()) {
        val entry = iter.next()
        if (now - entry.value > STALE_INIT_MS) {
          iter.remove()
        }
      }
      if (initTimes.size >= MAX_TRACKED_INITS) {
        initTimes.clear()
      }
    }
    initTimes[dataSpec] = now
  }

  override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
    if (!isNetwork || source is SeamlessFlvRelayDataSource) return
    val startedAt = initTimes.remove(dataSpec)
    if (startedAt != null) {
      val ttfb = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(1L)
      CdnHealthTracker.recordSuccess(dataSpec.uri.toString(), ttfb)
    }
  }

  override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
    if (bytesTransferred > 0) {
      totalBytes.addAndGet(bytesTransferred.toLong())
    }
  }

  override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
    initTimes.remove(dataSpec)
  }
}

private class MutablePlaybackStatsHolder {
  @Volatile var stats: StreamPlaybackStats = StreamPlaybackStats()
  @Volatile var containerDeclaredFps: Int = 0
}

private class SurfaceContainerHolder {
  var container: LeanVideoSurfaceContainer? = null
}

private data class BuiltPlayerInstance(
  val player: ExoPlayer,
  val sharpenInitFailed: Boolean,
)

/**
 * Lean dual-mode video host supporting both:
 * - [SurfaceView]: zero-copy HWC hardware video plane (best 60fps efficiency on Amlogic / low-spec boxes).
 * - [TextureView]: hardware-decoded via MediaCodec and GPU-composited into the calibrated sRGB UI plane,
 *   bypassing MStar/MediaTek (`OMX.MS.*`) TV hardware video-overlay PQ over-boost & HDR overexposure.
 */
private class LeanVideoSurfaceContainer(
  context: Context,
  initialUseTextureView: Boolean,
) : FrameLayout(context) {
  var boundPlayer: Player? = null
  private var useTextureView: Boolean = initialUseTextureView
  private var surfaceView: SurfaceView? = null
  private var textureView: TextureView? = null

  private val activeVideoView: View
    get() = if (useTextureView) textureView!! else surfaceView!!

  var videoAspectRatio: Float = 0f
    set(value) {
      if (kotlin.math.abs(field - value) > 0.001f) {
        field = value
        requestLayout()
      }
    }

  var scaleMode: VideoScaleMode = VideoScaleMode.Fit
    set(value) {
      if (field != value) {
        field = value
        requestLayout()
      }
    }

  init {
    setBackgroundColor(AndroidColor.BLACK)
    clipChildren = true
    isFocusable = false
    isFocusableInTouchMode = false
    descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
    keepScreenOn = false
    mountActiveView()
  }

  private fun mountActiveView() {
    removeAllViews()
    surfaceView = null
    textureView = null
    val view: View = if (useTextureView) {
      TextureView(context).apply {
        isFocusable = false
        isFocusableInTouchMode = false
        isOpaque = true
      }.also { textureView = it }
    } else {
      SurfaceView(context).apply {
        isFocusable = false
        isFocusableInTouchMode = false
      }.also { surfaceView = it }
    }
    addView(
      view,
      LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT, Gravity.CENTER),
    )
  }

  fun bind(player: Player, wantTextureView: Boolean) {
    val surfaceChanged = useTextureView != wantTextureView
    val playerChanged = boundPlayer !== player
    if (!surfaceChanged && !playerChanged) return

    detachFromPlayer()
    if (surfaceChanged) {
      useTextureView = wantTextureView
      mountActiveView()
    }
    boundPlayer = player
    if (useTextureView) {
      textureView?.let { player.setVideoTextureView(it) }
    } else {
      surfaceView?.let { player.setVideoSurfaceView(it) }
    }
    requestLayout()
  }

  fun detachFromPlayer() {
    val p = boundPlayer ?: return
    if (useTextureView) {
      textureView?.let { p.clearVideoTextureView(it) }
    } else {
      surfaceView?.let { p.clearVideoSurfaceView(it) }
    }
    boundPlayer = null
  }

  override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
    super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    val parentW = measuredWidth
    val parentH = measuredHeight
    if (parentW <= 0 || parentH <= 0) return

    val targetView = activeVideoView
    val aspect = videoAspectRatio
    if (aspect <= 0f || scaleMode == VideoScaleMode.Stretch) {
      targetView.measure(
        MeasureSpec.makeMeasureSpec(parentW, MeasureSpec.EXACTLY),
        MeasureSpec.makeMeasureSpec(parentH, MeasureSpec.EXACTLY),
      )
      return
    }

    val boxAspect = parentW.toFloat() / parentH.toFloat()
    val deformation = aspect / boxAspect - 1f
    if (kotlin.math.abs(deformation) <= 0.01f) {
      targetView.measure(
        MeasureSpec.makeMeasureSpec(parentW, MeasureSpec.EXACTLY),
        MeasureSpec.makeMeasureSpec(parentH, MeasureSpec.EXACTLY),
      )
      return
    }

    var targetW = parentW
    var targetH = parentH
    when (scaleMode) {
      VideoScaleMode.Fit -> {
        if (deformation > 0f) {
          targetH = (parentW / aspect).roundToInt().coerceAtLeast(1)
        } else {
          targetW = (parentH * aspect).roundToInt().coerceAtLeast(1)
        }
      }
      VideoScaleMode.CropZoom -> {
        if (!useTextureView) {
          // SurfaceView's SurfaceFlinger layer is not clipped by ancestor clipChildren, so expanding beyond
          // parentW/parentH bleeds over portrait chat panels. Keep SurfaceView bounded and rely on Media3's
          // C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING instead.
          targetW = parentW
          targetH = parentH
        } else if (deformation > 0f) {
          targetW = (parentH * aspect).roundToInt().coerceAtLeast(1)
        } else {
          targetH = (parentW / aspect).roundToInt().coerceAtLeast(1)
        }
      }
      VideoScaleMode.Stretch -> Unit
    }

    targetView.measure(
      MeasureSpec.makeMeasureSpec(targetW, MeasureSpec.EXACTLY),
      MeasureSpec.makeMeasureSpec(targetH, MeasureSpec.EXACTLY),
    )
  }
}

private fun buildStreamHeaders(url: String): Map<String, String> = buildMap {
  put(
    "User-Agent",
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36",
  )
  val u = url.lowercase()
  when {
    "huya" in u -> put("Referer", "https://www.huya.com/")
    "bilibili" in u || "bilivideo" in u || "hdslb" in u -> put("Referer", "https://live.bilibili.com/")
    "douyin" in u || "amemv" in u || "bytefcdn" in u || "ttlivecdn" in u || "ecombdimg" in u || "bytedance" in u || "byteimg" in u || "snssdk" in u ->
      put("Referer", "https://live.douyin.com/")
    "douyu" in u || "douyucdn" in u -> put("Referer", "https://www.douyu.com/")
  }
}

private fun isDouyinStreamUrl(url: String): Boolean {
  val u = url.lowercase()
  return "douyin" in u || "amemv" in u || "bytefcdn" in u || "ttlivecdn" in u || "ecombdimg" in u || "bytedance" in u || "byteimg" in u || "snssdk" in u
}

private fun isHlsManifestUrl(url: String): Boolean {
  val path = url.substringBefore('?').substringBefore('#').lowercase()
  return path.endsWith(".m3u8")
}

@OptIn(UnstableApi::class)
private fun isVideoDecoderError(error: PlaybackException): Boolean {
  if (error.errorCode !in 4000..4999) return false
  val causeChain = generateSequence<Throwable>(error) { it.cause }.toList()
  if (causeChain.any { it is MediaCodecVideoDecoderException }) return true

  val initEx = causeChain.filterIsInstance<MediaCodecRenderer.DecoderInitializationException>().firstOrNull()
  if (initEx != null) {
    val mime = initEx.mimeType ?: initEx.codecInfo?.mimeType
    if (mime != null) return mime.startsWith("video/", ignoreCase = true)
  }

  val decEx = causeChain.filterIsInstance<MediaCodecDecoderException>().firstOrNull()
  if (decEx != null) {
    val mime = decEx.codecInfo?.mimeType
    if (mime != null) return mime.startsWith("video/", ignoreCase = true)
  }

  val exoErr = error as? ExoPlaybackException
  if (exoErr != null) {
    val rendererMime = exoErr.rendererFormat?.sampleMimeType
    if (rendererMime != null) return rendererMime.startsWith("video/", ignoreCase = true)
    val rendererName = exoErr.rendererName
    if (rendererName != null) {
      if (rendererName.contains("Video", ignoreCase = true)) return true
      if (rendererName.contains("Audio", ignoreCase = true)) return false
    }
  }
  return false
}

private fun formatCodecShortName(sampleMimeType: String?, codecs: String?): String {
  val m = sampleMimeType?.lowercase().orEmpty()
  val c = codecs?.lowercase().orEmpty()
  return when {
    "av01" in m || "av01" in c -> "AV1"
    "hevc" in m || "hvc" in c || "hev" in c -> "HEVC"
    "avc" in m || "avc" in c -> "AVC"
    "vp9" in m -> "VP9"
    else -> ""
  }
}

private fun normalizeMeasuredFps(rawFps: Int): Int = when (rawFps) {
  in 57..63 -> 60
  in 48..52 -> 50
  in 28..32 -> 30
  in 23..26 -> 24
  else -> rawFps
}

@OptIn(UnstableApi::class)
@Composable
actual fun StreamPlayer(
  url: String,
  fullscreen: Boolean,
  liveMode: Boolean,
  scaleMode: VideoScaleMode,
  sharpenMode: VideoSharpenMode,
  renderMode: VideoRenderMode,
  forceSoftwareDecode: Boolean,
  reloadNonce: Int,
  codecResetGeneration: Int,
  proactiveRenewIntervalMs: Long,
  refreshStreamUrl: (suspend (rotateLine: Boolean) -> String?)?,
  onBufferingChanged: (Boolean) -> Unit,
  onVideoAspectRatioChanged: (Float?) -> Unit,
  onPlaybackStatsChanged: (StreamPlaybackStats) -> Unit,
  onSharpenAutoDowngraded: (VideoSharpenMode) -> Unit,
  onSharpenAutoDisabled: () -> Unit,
  onHardwareVideoDecoderFailed: () -> Unit,
  onStallDetected: (String) -> Unit,
  onHealthyPlayback: () -> Unit,
  onError: (String) -> Unit,
  modifier: Modifier,
) {
  val context = LocalContext.current
  val deviceProfile = LocalDeviceProfile.current
  val memoryTier = remember(context) { deviceMemoryTier(context) }
  val isLowSpec = memoryTier == DeviceMemoryTier.Low
  val isSystemTv = remember(context, deviceProfile.isSystemTv) {
    deviceProfile.isSystemTv || isSystemAndroidTv(context)
  }
  var measuredAspect by remember { mutableFloatStateOf(16f / 9f) }
  var casFallbackDisabled by remember { mutableStateOf(false) }
  // Key on (renderMode, codecResetGeneration) rather than `url` so URL rotations / self-heal reloads
  // preserve software fallback, while an explicit codec reset (e.g. HEVC -> AVC downgrade) gives the
  // new hardware decoder a fresh chance before PlayerScreen latches `forceSoftwareDecode = true`.
  var internalSoftwareFallback by remember(renderMode, codecResetGeneration) { mutableStateOf(false) }

  // Reset GPU fallback flag if user explicitly turns enhancement Off and back On later.
  LaunchedEffect(sharpenMode) {
    if (sharpenMode == VideoSharpenMode.Off) {
      casFallbackDisabled = false
    }
  }

  val softwareDecodeActive = renderMode == VideoRenderMode.SoftwareSafe ||
    forceSoftwareDecode ||
    internalSoftwareFallback
  val colorSafeRenderActive = when {
    softwareDecodeActive -> true
    renderMode == VideoRenderMode.ColorSafe -> true
    renderMode == VideoRenderMode.SurfaceDirect -> false
    else -> DeviceMediaCapabilities.shouldUseColorSafeByDefault(isLowSpec = isLowSpec, isSystemTv = isSystemTv)
  }
  // Session-only bypass for HDR streams that should stay zero-copy native HDR (SurfaceDirect) or whose
  // non-BT.2020 colorInfo / GPU lacks OpenGL tone-mapping support. Never overwrites the user's SDR setting.
  // Keep single stable MutableState instances so DisposableEffect(player) / LaunchedEffect listeners never
  // write to stale states after a URL/mode change on a reused ExoPlayer instance.
  var hdrEffectBypass by remember { mutableStateOf(false) }
  var activeStreamIsHdr by remember { mutableStateOf(false) }
  var lastHdrResetKey by remember { mutableStateOf<Triple<String, Int, Boolean>?>(null) }
  val currentHdrResetKey = Triple(url, reloadNonce, colorSafeRenderActive)
  if (lastHdrResetKey != currentHdrResetKey) {
    lastHdrResetKey = currentHdrResetKey
    hdrEffectBypass = false
    activeStreamIsHdr = false
  }
  var downgradedSharpenMode by remember { mutableStateOf<VideoSharpenMode?>(null) }
  var lastRequestedSharpenMode by remember { mutableStateOf(sharpenMode) }
  if (lastRequestedSharpenMode != sharpenMode) {
    lastRequestedSharpenMode = sharpenMode
    downgradedSharpenMode = null
  }

  val effectiveSharpenMode = when {
    casFallbackDisabled || softwareDecodeActive || hdrEffectBypass -> VideoSharpenMode.Off
    downgradedSharpenMode != null -> downgradedSharpenMode!!
    else -> sharpenMode
  }
  val sharpenPipelineActive = effectiveSharpenMode != VideoSharpenMode.Off
  val useTextureView = colorSafeRenderActive ||
    softwareDecodeActive ||
    (sharpenPipelineActive && scaleMode == VideoScaleMode.CropZoom)

  // Only force Window into standard SDR color mode when Color-Safe rendering is active, preserving native
  // wide-color / HDR output in SurfaceDirect mode on OLED phones and calibrated HDR TVs.
  DisposableEffect(context, colorSafeRenderActive) {
    if (!colorSafeRenderActive) return@DisposableEffect onDispose {}
    val win = context.findHostActivity()?.window
    val priorColorMode = runCatching { win?.colorMode }.getOrNull()
    runCatching {
      if (win != null && win.colorMode != ActivityInfo.COLOR_MODE_DEFAULT) {
        win.colorMode = ActivityInfo.COLOR_MODE_DEFAULT
      }
    }
    onDispose {
      runCatching {
        if (win != null && priorColorMode != null && win.colorMode != priorColorMode) {
          win.colorMode = priorColorMode
        }
      }
    }
  }

  val enhanceEffect = remember {
    VideoEnhanceGlEffect(effectiveSharpenMode.shaderModeId, effectiveSharpenMode.sharpness)
  }
  SideEffect {
    enhanceEffect.updateConfig(effectiveSharpenMode.shaderModeId, effectiveSharpenMode.sharpness)
  }

  val byteCounter = remember { ByteCounterTransferListener() }
  val statsHolder = remember { MutablePlaybackStatsHolder() }
  val surfaceHolder = remember { SurfaceContainerHolder() }

  val currentUrl by rememberUpdatedState(url)
  val liveModeLatest by rememberUpdatedState(liveMode)
  val effectiveSharpenModeLatest by rememberUpdatedState(effectiveSharpenMode)
  val sharpenActiveLatest by rememberUpdatedState(sharpenPipelineActive)
  val softwareDecodeLatest by rememberUpdatedState(softwareDecodeActive)
  val useTextureViewLatest by rememberUpdatedState(useTextureView)
  val activeStreamIsHdrLatest by rememberUpdatedState(activeStreamIsHdr)
  val refreshUrlLatest by rememberUpdatedState(refreshStreamUrl)
  val onBufferingUpdated by rememberUpdatedState(onBufferingChanged)
  val onAspectUpdated by rememberUpdatedState(onVideoAspectRatioChanged)
  val onStatsUpdated by rememberUpdatedState(onPlaybackStatsChanged)
  val onSharpenAutoDowngradedUpdated by rememberUpdatedState(onSharpenAutoDowngraded)
  val onSharpenAutoDisabledUpdated by rememberUpdatedState(onSharpenAutoDisabled)
  val onHardwareVideoDecoderFailedUpdated by rememberUpdatedState(onHardwareVideoDecoderFailed)
  val onStallUpdated by rememberUpdatedState(onStallDetected)
  val onHealthyUpdated by rememberUpdatedState(onHealthyPlayback)
  val onErrorUpdated by rememberUpdatedState(onError)

  // On budget <=2GB RAM TV boxes, release idle grid cover bitmaps from RAM (kept on disk cache) so VPU graphic buffers never starve.
  LaunchedEffect(isLowSpec, fullscreen) {
    if (isLowSpec && fullscreen) {
      runCatching { Coil.imageLoader(context).memoryCache?.clear() }
    }
  }

  // Only recreate ExoPlayer when codecResetGeneration changes, OR when switching between SurfaceDirect / ColorSafe / SoftwareSafe / GPU enhance.
  // Toggling between `去色带` <-> `标准锐化` <-> `FSR超分` updates shader uniforms on the very next frame with zero reconnect!
  val playerInstance = remember(context, codecResetGeneration, sharpenPipelineActive, colorSafeRenderActive, softwareDecodeActive) {
    val targetBufferBytes = when (memoryTier) {
      DeviceMemoryTier.Low -> 12 * 1024 * 1024
      DeviceMemoryTier.Standard -> 24 * 1024 * 1024
      DeviceMemoryTier.High -> 32 * 1024 * 1024
    }
    val maxBufferMs = when (memoryTier) {
      DeviceMemoryTier.Low -> 12_000
      DeviceMemoryTier.Standard -> 16_000
      DeviceMemoryTier.High -> 18_000
    }

    val loadControl = DefaultLoadControl.Builder()
      .setAllocator(DefaultAllocator(/* trimOnReset = */ true, C.DEFAULT_BUFFER_SEGMENT_SIZE))
      .setBufferDurationsMs(
        /* minBufferMs = */ 4_000,
        /* maxBufferMs = */ maxBufferMs,
        // Keep initial playback threshold inside the 1.00x adaptive-speed deadband (0.8s..5.5s) so live
        // streams start at native 1.00x without immediately tripping 0.97x Sonic audio resampling.
        /* bufferForPlaybackMs = */ 1_500,
        /* bufferForPlaybackAfterRebufferMs = */ 2_000,
      )
      .setTargetBufferBytes(targetBufferBytes)
      .setPrioritizeTimeOverSizeThresholds(true)
      .setBackBuffer(/* backBufferDurationMs = */ 0, /* retainBackBufferFromKeyframe = */ false)
      .build()

    val renderersFactory = CatTvRenderersFactory(
      context = context,
      colorSafeActive = colorSafeRenderActive,
      sharpenPipelineActive = sharpenPipelineActive,
      softwareDecodeActive = softwareDecodeActive,
    )
      .setEnableDecoderFallback(true)
      .setMediaCodecSelector(CatTvMediaCodecSelector(preferSoftwareVideo = softwareDecodeActive))
      .apply {
        if (!softwareDecodeActive && DeviceMediaCapabilities.shouldForceAsyncCodecQueueing()) {
          forceEnableMediaCodecAsynchronousQueueing()
        }
      }

    val trackSelector = DefaultTrackSelector(context)
    val audioAttributes = AudioAttributes.Builder()
      .setUsage(C.USAGE_MEDIA)
      .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
      .build()

    var sharpenInitFailed = false
    val builtPlayer = ExoPlayer.Builder(context)
      .setRenderersFactory(renderersFactory)
      .setTrackSelector(trackSelector)
      .setLoadControl(loadControl)
      .setAudioAttributes(audioAttributes, /* handleAudioFocus = */ true)
      .setHandleAudioBecomingNoisy(true)
      .setWakeMode(C.WAKE_MODE_NETWORK)
      .setVideoChangeFrameRateStrategy(C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS)
      .build()
      .apply {
        if (sharpenPipelineActive) {
          runCatching {
            setVideoEffects(listOf(enhanceEffect))
            AppLog.i("CatTV-Player", "enabled single-pass GPU enhance pipeline mode=$effectiveSharpenMode")
          }.onFailure { err ->
            AppLog.w("CatTV-Player", "failed to enable GPU enhance, falling back to zero-copy 60fps: ${err.message}")
            sharpenInitFailed = true
          }
        } else if (softwareDecodeActive) {
          AppLog.i("CatTV-Player", "software video decoder compatibility mode active")
        }
        playWhenReady = true
      }

    BuiltPlayerInstance(player = builtPlayer, sharpenInitFailed = sharpenInitFailed)
  }
  val player = playerInstance.player
  var keepScreenOnActive by remember(player) { mutableStateOf(false) }

  LaunchedEffect(playerInstance) {
    if (playerInstance.sharpenInitFailed && !casFallbackDisabled) {
      casFallbackDisabled = true
      onSharpenAutoDisabledUpdated()
    }
  }

  LaunchedEffect(player, scaleMode, useTextureView) {
    // When using SurfaceView in CropZoom mode, delegate center-crop to MediaCodec/SurfaceView video scaling
    // so SurfaceFlinger never bleeds outside the container bounds.
    val mode = if (!useTextureView && scaleMode == VideoScaleMode.CropZoom) {
      C.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
    } else {
      C.VIDEO_SCALING_MODE_SCALE_TO_FIT
    }
    runCatching { player.videoScalingMode = mode }
  }

  LaunchedEffect(player, url, liveMode, reloadNonce) {
    onBufferingUpdated(true)
    byteCounter.reset()
    statsHolder.containerDeclaredFps = 0
    statsHolder.stats = StreamPlaybackStats(
      colorSafeActive = colorSafeRenderActive,
      softwareDecodeActive = softwareDecodeActive,
    )
    onStatsUpdated(statsHolder.stats)

    val headers = buildStreamHeaders(url)
    val useSeamlessFlvRelay = liveMode && refreshUrlLatest != null && isLiveHttpFlvUrl(url)

    val mediaSource = if (useSeamlessFlvRelay) {
      val standbyBufferLimitBytes = when (memoryTier) {
        DeviceMemoryTier.Low -> 4 * 1024 * 1024
        DeviceMemoryTier.Standard -> 8 * 1024 * 1024
        DeviceMemoryTier.High -> 10 * 1024 * 1024
      }
      val relayFactory = DataSource.Factory {
        SeamlessFlvRelayDataSource(
          initialUrl = url,
          requestHeaders = headers,
          proactiveRenewIntervalMs = proactiveRenewIntervalMs,
          maxStandbyBufferBytes = standbyBufferLimitBytes,
          refreshStreamUrl = { rotateLine -> refreshUrlLatest?.invoke(rotateLine) },
        ).apply {
          addTransferListener(byteCounter)
        }
      }
      ProgressiveMediaSource.Factory(relayFactory, HevcFlvExtractor.FACTORY)
        .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(0))
        .createMediaSource(MediaItem.fromUri(Uri.parse(url)))
    } else {
      // Reuse SharedOkHttp persistent HTTP/2 + TLS connection pool for HLS segments and direct streams.
      val okHttpFactory = OkHttpDataSource.Factory(SharedOkHttp.hlsStreamClient as Call.Factory)
        .setTransferListener(byteCounter)
        .setDefaultRequestProperties(headers)

      // Douyin HLS uses ~3s segments (12-18s live window), where a 4.8s offset buffers 20Mbps 60fps streams smoothly.
      // Bilibili fMP4 HLS uses ~1s segments with a tight ~3-4s sliding window; forcing 4.8s triggers ERROR_CODE_BEHIND_LIVE_WINDOW,
      // so let Media3 auto-size target offset (C.TIME_UNSET) from the playlist's real live edge!
      val liveTargetOffsetMs = when {
        !liveMode -> 0L
        isDouyinStreamUrl(url) -> 4_800L
        else -> C.TIME_UNSET
      }
      val mediaItem = MediaItem.Builder()
        .setUri(Uri.parse(url))
        .setLiveConfiguration(
          MediaItem.LiveConfiguration.Builder()
            .setTargetOffsetMs(liveTargetOffsetMs)
            .setMinPlaybackSpeed(if (liveMode) 0.97f else 1.0f)
            .setMaxPlaybackSpeed(if (liveMode) 1.04f else 1.0f)
            .build(),
        )
        .build()

      val errorPolicy = DefaultLoadErrorHandlingPolicy(if (liveMode) 4 else 3)
      if (isHlsManifestUrl(url)) {
        HlsMediaSource.Factory(okHttpFactory)
          .setAllowChunklessPreparation(true)
          .setLoadErrorHandlingPolicy(errorPolicy)
          .createMediaSource(mediaItem)
      } else {
        val defaultExtractors = DefaultExtractorsFactory()
        val hevcAwareExtractors = ExtractorsFactory {
          arrayOf<Extractor>(HevcFlvExtractor()) + defaultExtractors.createExtractors()
        }
        DefaultMediaSourceFactory(context, hevcAwareExtractors)
          .setDataSourceFactory(okHttpFactory)
          .setLoadErrorHandlingPolicy(errorPolicy)
          .createMediaSource(mediaItem)
      }
    }

    player.setMediaSource(mediaSource)
    player.playWhenReady = true
    player.prepare()
  }

  // Smooth Micro-Speed Live Buffer Control for HTTP-FLV / progressive live streams:
  // (HLS streams already use ExoPlayer's LiveConfiguration DefaultLivePlaybackSpeedControl; avoiding double control prevents oscillation!)
  // Keeps speed strictly 1.00x during healthy 0.8s-5.5s buffer (with a 4.5s startup grace window after STATE_READY
  // so 1.5s bufferForPlaybackMs never triggers immediate 0.97x Sonic audio resampling or breaks 60Hz frame pacing).
  LaunchedEffect(player, url, liveMode, reloadNonce) {
    // Always reset speed to 1.0f on channel switch / reload across ALL stream types so prior 0.97x/1.04x never sticks.
    runCatching {
      if (player.playbackParameters.speed != 1.0f) {
        player.playbackParameters = PlaybackParameters(1.0f)
      }
    }
    val isHls = isHlsManifestUrl(url)
    if (!liveMode || isHls) {
      return@LaunchedEffect
    }
    var currentSpeed = 1.0f
    var firstReadyAtMs = 0L
    while (isActive) {
      delay(1_200L)
      val audioMime = player.audioFormat?.sampleMimeType
      val isBitStreamPassthroughAudio =
        audioMime.equals(MimeTypes.AUDIO_AC3, ignoreCase = true) ||
          audioMime.equals(MimeTypes.AUDIO_E_AC3, ignoreCase = true) ||
          audioMime.equals(MimeTypes.AUDIO_E_AC3_JOC, ignoreCase = true)
      if (player.playbackState != Player.STATE_READY || !player.playWhenReady || isBitStreamPassthroughAudio) {
        if (player.playbackState != Player.STATE_READY) {
          firstReadyAtMs = 0L
        }
        if (currentSpeed != 1.0f) {
          currentSpeed = 1.0f
          runCatching { player.playbackParameters = PlaybackParameters(1.0f) }
        }
        continue
      }
      val nowMs = SystemClock.elapsedRealtime()
      if (firstReadyAtMs == 0L) {
        firstReadyAtMs = nowMs
      }
      // Allow initial live-edge buffer to settle before engaging micro-speed adjustments.
      if (nowMs - firstReadyAtMs < 4_500L) {
        continue
      }
      val bufferedMs = player.totalBufferedDuration.coerceAtLeast(0L)
      val targetSpeed = when {
        bufferedMs < 800L -> 0.97f
        bufferedMs > 5_500L -> 1.04f
        currentSpeed < 1.0f && bufferedMs < 1_600L -> 0.97f
        currentSpeed > 1.0f && bufferedMs > 3_500L -> 1.04f
        else -> 1.0f
      }
      if (targetSpeed != currentSpeed) {
        currentSpeed = targetSpeed
        runCatching { player.playbackParameters = PlaybackParameters(targetSpeed) }
        AppLog.d("CatTV-Player", "adaptive live speed=$targetSpeed bufferedMs=$bufferedMs")
      }
    }
  }

  // Live Stream Anti-Freeze Watchdog + Rolling 6s Bitrate Meter + Real Rendered FPS Meter + 60fps Drop-Frame Guard
  LaunchedEffect(player, url, reloadNonce, liveMode) {
    if (!liveMode) return@LaunchedEffect
    var bufferingTicks = 0
    var frozenReadyTicks = 0
    var healthyReadyTicks = 0
    var consecutiveDropTicks = 0
    var telemetryLogTicks = 0
    var lastPosition = Long.MIN_VALUE
    var lastRenderedFrames = -1
    var lastDroppedFrames = -1
    var lastTickElapsedMs = SystemClock.elapsedRealtime()
    var adaptiveParams = VideoEnhanceAdaptiveParams()
    enhanceEffect.updateAdaptiveParams(adaptiveParams)

    // 4-slot sliding window (6 seconds @ 2s/tick) smooths both HTTP-FLV steady streams and HLS burst segments.
    val histBytes = LongArray(4)
    val histTimes = LongArray(4)
    var histWrite = 0
    var histCount = 0
    val initNow = SystemClock.elapsedRealtime()
    val initBytes = byteCounter.totalBytes.get()
    histBytes[0] = initBytes
    histTimes[0] = initNow
    histWrite = 1
    histCount = 1

    while (isActive) {
      delay(2_000L)

      val nowMs = SystemClock.elapsedRealtime()
      val tickDtMs = (nowMs - lastTickElapsedMs).coerceAtLeast(1L)
      lastTickElapsedMs = nowMs

      val curBytes = byteCounter.totalBytes.get()
      val oldestIdx = if (histCount < histBytes.size) 0 else histWrite
      val dtMs = (nowMs - histTimes[oldestIdx]).coerceAtLeast(1L)
      val dBytes = (curBytes - histBytes[oldestIdx]).coerceAtLeast(0L)
      histBytes[histWrite] = curBytes
      histTimes[histWrite] = nowMs
      histWrite = (histWrite + 1) % histBytes.size
      if (histCount < histBytes.size) histCount += 1

      var statsChanged = false
      var nextStats = statsHolder.stats

      if (dtMs >= 1_500L && dBytes > 0L) {
        val measuredKbps = ((dBytes * 8L) / dtMs).toInt().coerceIn(0, 200_000)
        if (kotlin.math.abs(nextStats.bitrateKbps - measuredKbps) >= 60 || nextStats.bitrateKbps == 0) {
          nextStats = nextStats.copy(bitrateKbps = measuredKbps)
          statsChanged = true
        }
      }

      val state = player.playbackState
      val wantsPlay = player.playWhenReady

      if (!wantsPlay) {
        bufferingTicks = 0
        frozenReadyTicks = 0
        consecutiveDropTicks = 0
        if (statsChanged) {
          statsHolder.stats = nextStats
          onStatsUpdated(nextStats)
        }
        continue
      }

      when (state) {
        Player.STATE_BUFFERING -> {
          frozenReadyTicks = 0
          healthyReadyTicks = 0
          consecutiveDropTicks = 0
          bufferingTicks += 1
          if (bufferingTicks >= 5) {
            bufferingTicks = 0
            CdnHealthTracker.recordFailure(currentUrl, isStallTimeout = true)
            AppLog.w("CatTV-Player", "watchdog: buffering stalled >10s, requesting stream self-heal url=${redactStreamUrlForLog(currentUrl)}")
            onStallUpdated("buffering_timeout")
          }
        }

        Player.STATE_READY -> {
          bufferingTicks = 0
          val pos = player.currentPosition
          val hasVideoTrack = player.videoFormat != null
          val counters = player.videoDecoderCounters
          counters?.ensureUpdated()
          val renderedFrames = counters?.renderedOutputBufferCount ?: -1
          val droppedFrames = counters?.droppedBufferCount ?: -1

          // Measure live rendered FPS directly from hardware decoder output counters (works on HTTP-FLV streams that omit container FPS!).
          // When Media3 VideoSink (GPU effects) is active, renderedOutputBufferCount counts frames fed into VideoSink while
          // VideoSink.onFrameDropped() independently increments droppedBufferCount, so subtract droppedDelta for true display FPS.
          if (hasVideoTrack && lastRenderedFrames >= 0 && renderedFrames > lastRenderedFrames && tickDtMs >= 1_500L) {
            val rawRenderedDelta = renderedFrames - lastRenderedFrames
            val sinkDroppedDelta = if (sharpenActiveLatest && lastDroppedFrames >= 0 && droppedFrames >= lastDroppedFrames) {
              droppedFrames - lastDroppedFrames
            } else {
              0
            }
            val displayedDelta = (rawRenderedDelta - sinkDroppedDelta).coerceAtLeast(0)
            if (displayedDelta > 0) {
              val rawFps = ((displayedDelta * 1000.0) / tickDtMs).roundToInt().coerceIn(1, 144)
              val displayFps = normalizeMeasuredFps(rawFps)
              if (statsHolder.containerDeclaredFps <= 0 || kotlin.math.abs(nextStats.fps - displayFps) >= 5) {
                if (nextStats.fps != displayFps) {
                  nextStats = nextStats.copy(fps = displayFps)
                  statsChanged = true
                }
              }
            }
          }

          // Bitrate/codec-adaptive shader tuning (EMA-smoothed to prevent pumping on HLS burst boundaries).
          if (sharpenActiveLatest) {
            val targetAdaptive = VideoEnhanceParams.computeTargetAdaptiveParams(
              width = nextStats.width,
              height = nextStats.height,
              fps = nextStats.fps,
              bitrateKbps = nextStats.bitrateKbps,
              codecShortName = nextStats.codec,
            )
            adaptiveParams = VideoEnhanceParams.smoothAdaptiveParams(adaptiveParams, targetAdaptive)
            enhanceEffect.updateAdaptiveParams(adaptiveParams)
          }

          // High-FPS Priority Auto-Guard: if an optional GPU shader causes sustained dropped frames (>8fps dropped for 4s),
          // step down seamlessly first (Fsr -> Standard luma CAS without ExoPlayer rebuild), and only disable the GL
          // pipeline if drops persist so smooth 60fps playback always wins.
          if (sharpenActiveLatest && lastDroppedFrames >= 0 && droppedFrames >= lastDroppedFrames) {
            val droppedDelta = droppedFrames - lastDroppedFrames
            if (droppedDelta >= 16) {
              consecutiveDropTicks += 1
              if (consecutiveDropTicks >= 2) {
                consecutiveDropTicks = 0
                val nextMode = VideoEnhanceParams.nextDowngradedSharpenMode(effectiveSharpenModeLatest)
                if (nextMode != VideoSharpenMode.Off) {
                  AppLog.w(
                    "CatTV-Player",
                    "high-FPS guard triggered: dropped=$droppedDelta frames/2s with $effectiveSharpenModeLatest; stepping down in-place to $nextMode",
                  )
                  downgradedSharpenMode = nextMode
                  onSharpenAutoDowngradedUpdated(nextMode)
                } else {
                  AppLog.w(
                    "CatTV-Player",
                    "high-FPS guard triggered: dropped=$droppedDelta frames/2s with GPU shader ($effectiveSharpenModeLatest); reverting to zero-copy 60fps",
                  )
                  casFallbackDisabled = true
                  onSharpenAutoDisabledUpdated()
                }
              }
            } else {
              consecutiveDropTicks = 0
            }
          } else {
            consecutiveDropTicks = 0
          }

          telemetryLogTicks += 1
          if (telemetryLogTicks % 4 == 0 && renderedFrames >= 0) {
            val renderedDelta = if (lastRenderedFrames >= 0) (renderedFrames - lastRenderedFrames).coerceAtLeast(0) else 0
            val droppedDelta = if (lastDroppedFrames >= 0 && droppedFrames >= 0) (droppedFrames - lastDroppedFrames).coerceAtLeast(0) else 0
            AppLog.i(
              "CatTV-Player",
              "telemetry ${nextStats.width}x${nextStats.height} fps=${nextStats.fps} kbps=${nextStats.bitrateKbps} codec=${nextStats.codec} renderedTotal=$renderedFrames(+${renderedDelta}) droppedTotal=$droppedFrames(+${droppedDelta}) bufMs=${player.totalBufferedDuration} sharpen=$effectiveSharpenModeLatest swDecode=$softwareDecodeLatest",
            )
          }
          lastDroppedFrames = droppedFrames

          val posAdvanced = lastPosition == Long.MIN_VALUE || pos != lastPosition
          val hasCounter = hasVideoTrack && renderedFrames >= 0 && lastRenderedFrames >= 0
          val videoAdvanced = !hasCounter || renderedFrames != lastRenderedFrames
          lastPosition = pos
          lastRenderedFrames = renderedFrames

          val isProgressing = if (hasCounter) videoAdvanced else posAdvanced
          if (!isProgressing) {
            healthyReadyTicks = 0
            frozenReadyTicks += 1
            if (frozenReadyTicks >= 4) {
              frozenReadyTicks = 0
              val reason = if (hasCounter && !videoAdvanced && posAdvanced) "video_decoder_frozen" else "playback_position_frozen"
              AppLog.w("CatTV-Player", "watchdog: $reason >8s, requesting stream self-heal url=${redactStreamUrlForLog(currentUrl)}")
              onStallUpdated(reason)
            }
          } else {
            frozenReadyTicks = 0
            healthyReadyTicks += 1
            if (healthyReadyTicks == 5) {
              onHealthyUpdated()
            }
          }
        }

        else -> {
          bufferingTicks = 0
          frozenReadyTicks = 0
          consecutiveDropTicks = 0
        }
      }

      if (statsChanged) {
        statsHolder.stats = nextStats
        onStatsUpdated(nextStats)
      }
    }
  }

  DisposableEffect(player) {
    var behindLiveWindowCount = 0
    var behindLiveWindowFirstMs = 0L

    fun syncKeepScreenOn() {
      val active = player.isPlaying || (player.playWhenReady && player.playbackState == Player.STATE_BUFFERING)
      keepScreenOnActive = active
      surfaceHolder.container?.keepScreenOn = active
    }

    val listener = object : Player.Listener {
      override fun onIsPlayingChanged(isPlaying: Boolean) {
        syncKeepScreenOn()
      }

      override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        syncKeepScreenOn()
      }

      override fun onPlaybackStateChanged(playbackState: Int) {
        syncKeepScreenOn()
        when (playbackState) {
          Player.STATE_BUFFERING -> onBufferingUpdated(true)
          Player.STATE_READY -> onBufferingUpdated(false)
          Player.STATE_ENDED -> {
            onBufferingUpdated(false)
            if (liveModeLatest) {
              AppLog.w("CatTV-Player", "live stream hit STATE_ENDED (CDN EOF); triggering self-heal url=${redactStreamUrlForLog(currentUrl)}")
              onStallUpdated("live_eof")
            }
          }
          Player.STATE_IDLE -> onBufferingUpdated(false)
        }
      }

      override fun onPlayerError(error: PlaybackException) {
        val activeUrl = currentUrl
        val redactedUrl = redactStreamUrlForLog(activeUrl)
        onBufferingUpdated(false)
        keepScreenOnActive = false
        surfaceHolder.container?.keepScreenOn = false
        AppLog.e("CatTV-Player", "ExoPlayer error url=$redactedUrl code=${error.errorCodeName}", error)

        // 1. If optional GPU shader or OpenGL HDR tone-mapper fails on an exotic GPU driver, revert cleanly.
        val isGlEffectError = sharpenActiveLatest && (
          error.errorCode == PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSOR_INIT_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED ||
            generateSequence<Throwable>(error) { it.cause }.any {
              it is VideoFrameProcessingException || it is VideoSink.VideoSinkException
            }
          )
        if (isGlEffectError) {
          if (activeStreamIsHdrLatest) {
            AppLog.w("CatTV-Player", "bypassing GPU enhancement for current HDR stream after GL/tone-map error (preserving SDR user setting)")
            hdrEffectBypass = true
          } else {
            AppLog.w("CatTV-Player", "disabling GPU video enhancement after VideoFrameProcessingException")
            casFallbackDisabled = true
            onSharpenAutoDisabledUpdated()
          }
          return
        }

        // 2. If hardware VIDEO MediaCodec fails on an incompatible TV/box decoder (4xxx), fall back to software
        // video decoding and notify the parent screen so it can downgrade HEVC/AV1 to H.264.
        if (isVideoDecoderError(error) && !softwareDecodeLatest) {
          AppLog.w("CatTV-Player", "hardware video decoder error (${error.errorCodeName}); falling back to software video decoder")
          internalSoftwareFallback = true
          onHardwareVideoDecoderFailedUpdated()
          return
        }

        // 3. Recover cleanly from HDMI ARC/eARC AudioTrack initialization/write failures (5xxx).
        val isAudioTrackError = error.errorCode in 5000..5999
        if (isAudioTrackError && liveModeLatest) {
          AppLog.w("CatTV-Player", "audio track error (${error.errorCodeName}); requesting clean codec/audio reset")
          onStallUpdated("audio_track_error")
          return
        }

        val isNetworkError = error.errorCode in 2000..2999
        if (isNetworkError) {
          CdnHealthTracker.recordFailure(activeUrl, isStallTimeout = error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT)
        }

        if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
          val now = SystemClock.elapsedRealtime()
          if (behindLiveWindowCount == 0 || now - behindLiveWindowFirstMs > 20_000L) {
            behindLiveWindowFirstMs = now
            behindLiveWindowCount = 1
          } else {
            behindLiveWindowCount += 1
          }
          if (behindLiveWindowCount <= 3) {
            AppLog.w("CatTV-Player", "behind live window (#$behindLiveWindowCount/3), seeking to live edge url=$redactedUrl")
            runCatching {
              player.seekToDefaultPosition()
              player.prepare()
            }
            return
          }
          behindLiveWindowCount = 0
          AppLog.w("CatTV-Player", "behind live window exceeded 3 retries in 20s; escalating self-heal url=$redactedUrl")
          if (liveModeLatest) {
            onStallUpdated("behind_live_window")
          } else {
            onErrorUpdated("直播进度落后过多，请切换线路重试")
          }
          return
        }

        val causeMsg = generateSequence(error.cause) { it.cause }
          .mapNotNull { it.message }
          .firstOrNull { it.contains("Invalid input to toASCII") }

        if (causeMsg != null && activeUrl.startsWith("https://")) {
          AppLog.w("CatTV-Player", "retrying with http due to toASCII failure. url=$redactedUrl")
          onErrorUpdated("__retry_http__:" + activeUrl.replaceFirst("https://", "http://"))
          return
        }

        onErrorUpdated(error.message ?: "播放器错误: ${error.errorCodeName}")
      }

      override fun onTracksChanged(tracks: Tracks) {
        val selectedVideo = tracks.groups
          .filter { it.type == C.TRACK_TYPE_VIDEO }
          .flatMap { g -> (0 until g.length).mapNotNull { idx -> if (g.isTrackSelected(idx)) g.getTrackFormat(idx) else null } }

        val vFormat = selectedVideo.firstOrNull()
        if (vFormat != null) {
          val ci = vFormat.colorInfo
          val isHdr = ColorInfo.isTransferHdr(ci)
          activeStreamIsHdr = isHdr
          val hdrDecision = VideoEnhanceParams.resolveHdrPipelineDecision(
            isHdr = isHdr,
            isBt2020ColorSpace = ci?.colorSpace == C.COLOR_SPACE_BT2020,
            hasHdrStaticInfo = ci?.hdrStaticInfo != null,
            colorSafeActive = colorSafeRenderActive,
            sharpenPipelineActive = sharpenActiveLatest,
            sdkInt = Build.VERSION.SDK_INT,
          )
          if (hdrDecision.bypassGlPipeline && !hdrEffectBypass) {
            AppLog.i(
              "CatTV-Player",
              "bypassing GPU enhance for HDR stream (colorSafe=$colorSafeRenderActive colorInfo=$ci) to preserve native HDR / safe tone-mapping",
            )
            hdrEffectBypass = true
          }

          val fpsInt = if (vFormat.frameRate > 0f) vFormat.frameRate.roundToInt() else 0
          statsHolder.containerDeclaredFps = fpsInt
          val nextW = if (vFormat.width > 0) vFormat.width else statsHolder.stats.width
          val nextH = if (vFormat.height > 0) vFormat.height else statsHolder.stats.height
          val updated = statsHolder.stats.copy(
            width = nextW,
            height = nextH,
            fps = if (fpsInt > 0) fpsInt else statsHolder.stats.fps,
            codec = formatCodecShortName(vFormat.sampleMimeType, vFormat.codecs),
            colorSafeActive = colorSafeRenderActive,
            softwareDecodeActive = softwareDecodeLatest,
          )
          statsHolder.stats = updated
          onStatsUpdated(updated)
        }
      }

      override fun onVideoSizeChanged(videoSize: VideoSize) {
        val rawW = videoSize.width
        val rawH = videoSize.height
        val rotation = videoSize.unappliedRotationDegrees
        val pixelRatio = videoSize.pixelWidthHeightRatio

        val (w, h) = if (rotation == 90 || rotation == 270) rawH to rawW else rawW to rawH
        val aspect = if (w > 0 && h > 0) (w.toFloat() * pixelRatio) / h.toFloat() else null
        if (aspect != null && aspect > 0f) {
          measuredAspect = aspect
        }
        if (w > 0 && h > 0 && (statsHolder.stats.width != w || statsHolder.stats.height != h)) {
          val updated = statsHolder.stats.copy(width = w, height = h)
          statsHolder.stats = updated
          onStatsUpdated(updated)
        }
        onAspectUpdated(aspect)
      }

      override fun onRenderedFirstFrame() {
        onBufferingUpdated(false)
        syncKeepScreenOn()
        AppLog.i(
          "CatTV-Player",
          "rendered first frame url=${redactStreamUrlForLog(currentUrl)} sharpen=$effectiveSharpenModeLatest swDecode=$softwareDecodeLatest render=${
            when {
              colorSafeRenderActive -> "TextureView(ColorSafe)"
              useTextureViewLatest -> "TextureView(SharpenCrop)"
              else -> "SurfaceView(Direct)"
            }
          }",
        )
      }
    }

    player.addListener(listener)
    syncKeepScreenOn()
    onDispose {
      player.removeListener(listener)
      surfaceHolder.container?.let { c ->
        if (c.boundPlayer === player) {
          c.detachFromPlayer()
        }
      }
      player.release()
    }
  }

  @Suppress("DEPRECATION")
  val composeLifecycleOwner = LocalLifecycleOwner.current

  DisposableEffect(player, composeLifecycleOwner) {
    val lifecycleOwner = composeLifecycleOwner ?: context.findLifecycleOwner()
    var pausedByLifecycle = false
    val lifecycleObserver = LifecycleEventObserver { _, event ->
      when (event) {
        Lifecycle.Event.ON_STOP -> {
          if (player.playbackState != Player.STATE_IDLE) {
            pausedByLifecycle = true
            player.playWhenReady = false
            player.stop()
          }
          keepScreenOnActive = false
          surfaceHolder.container?.keepScreenOn = false
        }
        Lifecycle.Event.ON_START -> {
          if (pausedByLifecycle) {
            pausedByLifecycle = false
            if (liveModeLatest) {
              onStallUpdated("resume_from_background")
            } else {
              runCatching {
                player.seekToDefaultPosition()
                player.prepare()
                player.playWhenReady = true
              }
            }
          }
        }
        else -> Unit
      }
    }

    lifecycleOwner?.lifecycle?.addObserver(lifecycleObserver)
    onDispose {
      lifecycleOwner?.lifecycle?.removeObserver(lifecycleObserver)
    }
  }

  AndroidView(
    modifier = modifier,
    factory = { ctx ->
      LeanVideoSurfaceContainer(ctx, initialUseTextureView = useTextureView).apply {
        surfaceHolder.container = this
        this.scaleMode = scaleMode
        this.videoAspectRatio = measuredAspect
        this.keepScreenOn = keepScreenOnActive
        this.bind(player = player, wantTextureView = useTextureView)
      }
    },
    update = { container ->
      surfaceHolder.container = container
      container.scaleMode = scaleMode
      container.videoAspectRatio = measuredAspect
      container.keepScreenOn = keepScreenOnActive
      container.bind(player = player, wantTextureView = useTextureView)
    },
    onRelease = { container ->
      container.detachFromPlayer()
      if (surfaceHolder.container === container) {
        surfaceHolder.container = null
      }
    },
  )
}
