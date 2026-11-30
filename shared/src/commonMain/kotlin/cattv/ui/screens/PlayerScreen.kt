package cattv.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import cattv.model.Platform
import cattv.model.Streamer
import cattv.repo.DouyuPlayInfo
import cattv.state.AppState
import cattv.ui.components.CategoryPill
import cattv.ui.components.NetworkImage
import cattv.ui.components.tvFocusRing
import cattv.ui.player.CanvasDanmakuOverlay
import cattv.ui.player.IndexedDanmakuMessage
import cattv.ui.player.StreamPlaybackStats
import cattv.ui.player.StreamPlayer
import cattv.ui.player.VideoRenderMode
import cattv.ui.player.VideoScaleMode
import cattv.ui.player.VideoSharpenMode
import cattv.ui.player.rememberDanmakuEngineState
import cattv.ui.system.FullscreenEffect
import cattv.ui.system.LocalIsTv
import cattv.ui.system.PlatformBackHandler
import cattv.ui.system.rememberPlayerSystemController
import cattv.util.AhoCorasickMatcher
import cattv.util.normalizeHttpUrl
import cattv.util.suspendRunCatching
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val MAX_AUTO_HEAL_ATTEMPTS = 4
// Douyu CDN enforces a ~300s (5-min) connection/token lease on H5 FLV streams; pre-warm & splice at 215s (85s early).
private const val DOUYU_PROACTIVE_RENEW_MS = 215_000L

private class RelayLineCursor {
  @kotlin.concurrent.Volatile var rotationOffset: Int = 0
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerScreen(
  appState: AppState,
  streamer: Streamer?,
  modifier: Modifier = Modifier,
  bilibiliLoggedIn: Boolean = false,
  douyuLoggedIn: Boolean = false,
  onOpenBilibiliLogin: () -> Unit = {},
  onOpenDouyuLogin: () -> Unit = {},
  loginDialogOpen: Boolean = false,
) {
  val isTv = LocalIsTv
  val roomSessionKey = streamer?.let { "${it.platform.name}:${it.roomId}" }

  var url by remember(roomSessionKey) { mutableStateOf<String?>(null) }
  var error by remember(roomSessionKey) { mutableStateOf<String?>(null) }
  var loading by remember(roomSessionKey) { mutableStateOf(false) }
  var isBuffering by remember(roomSessionKey) { mutableStateOf(false) }
  var playInfo by remember(roomSessionKey) { mutableStateOf<DouyuPlayInfo?>(null) }
  var streamerWentOffline by remember(roomSessionKey) { mutableStateOf(false) }

  var reloadNonce by remember(roomSessionKey) { mutableIntStateOf(0) }
  var codecResetGeneration by remember(roomSessionKey) { mutableIntStateOf(0) }
  var autoHealAttempt by remember(roomSessionKey) { mutableIntStateOf(0) }
  var autoHealHint by remember(roomSessionKey) { mutableStateOf<String?>(null) }
  var autoHealJob by remember(roomSessionKey) { mutableStateOf<Job?>(null) }
  var reloadJob by remember(roomSessionKey) { mutableStateOf<Job?>(null) }
  var reloadGen by remember(roomSessionKey) { mutableIntStateOf(0) }
  var hardwareHevcFailed by remember(roomSessionKey, appState.videoRenderMode) { mutableStateOf(false) }
  var hevcFallbackActive by remember(roomSessionKey, appState.videoRenderMode) { mutableStateOf(false) }
  var softwareFallbackActive by remember(roomSessionKey, appState.videoRenderMode) { mutableStateOf(false) }

  var selectedDouyuRate by remember(roomSessionKey) { mutableStateOf<String?>(null) }
  var selectedDouyuCdn by remember(roomSessionKey) { mutableStateOf<String?>(null) }
  var selectedHuyaRate by remember(roomSessionKey) { mutableStateOf<String?>(null) }
  var selectedHuyaCdn by remember(roomSessionKey) { mutableStateOf<String?>(null) }
  var selectedDouyinQuality by remember(roomSessionKey) { mutableStateOf<String?>(null) }
  var selectedBilibiliQn by remember(roomSessionKey) { mutableStateOf<Int?>(null) }

  var showSettings by remember(roomSessionKey) { mutableStateOf(false) }
  var danmakuEnabled by remember { mutableStateOf(true) }
  var videoScaleMode by remember { mutableStateOf(VideoScaleMode.Fit) }

  var videoAspectRatio by remember(roomSessionKey) { mutableStateOf<Float?>(null) }
  var videoReady by remember(roomSessionKey) { mutableStateOf(false) }
  var playbackStats by remember(roomSessionKey) { mutableStateOf(StreamPlaybackStats()) }

  var fullscreen by remember(roomSessionKey, isTv) { mutableStateOf(isTv) }
  var fullscreenEntry by remember(roomSessionKey) { mutableStateOf(FullscreenEntry.None) }

  // TV OSD States (Clean Split: Left Glass Channel Drawer vs Bottom Cinema Controls Dock)
  var tvOsdMode by remember { mutableStateOf(TvOsdMode.Hidden) }
  var tvBannerOnlyVisible by remember(roomSessionKey) { mutableStateOf(true) }
  var tvOsdExpandedSection by remember { mutableStateOf(TvOsdSection.None) }
  var tvOsdRestoreSection by remember { mutableStateOf(TvOsdSection.None) }
  var tvOsdRestoreSignal by remember { mutableIntStateOf(0) }
  var tvOsdFocusSignal by remember { mutableIntStateOf(0) }
  var tvOsdInteractionTick by remember { mutableIntStateOf(0) }
  var tvStatusCardHasFocus by remember { mutableStateOf(false) }

  val scope = rememberCoroutineScope()
  val videoFocusRequester = remember { FocusRequester() }
  val errorRetryFocusRequester = remember { FocusRequester() }
  val danmakuEngine = rememberDanmakuEngineState(roomSessionKey)

  DisposableEffect(Unit) {
    onDispose { appState.playerFullscreen = false }
  }
  DisposableEffect(roomSessionKey) {
    onDispose {
      autoHealJob?.cancel()
      autoHealJob = null
      reloadJob?.cancel()
      reloadJob = null
    }
  }
  LaunchedEffect(fullscreen, isTv) {
    appState.playerFullscreen = fullscreen || isTv
  }

  LaunchedEffect(roomSessionKey, isTv) {
    if (!isTv) return@LaunchedEffect
    tvBannerOnlyVisible = true
    delay(3_500L)
    tvBannerOnlyVisible = false
  }

  LaunchedEffect(tvOsdMode, tvOsdInteractionTick, loginDialogOpen) {
    if (tvOsdMode == TvOsdMode.Hidden || loginDialogOpen) return@LaunchedEffect
    delay(8_000L)
    tvOsdMode = TvOsdMode.Hidden
    tvOsdExpandedSection = TvOsdSection.None
    delay(40)
    runCatching { videoFocusRequester.requestFocus() }
  }

  fun defaultPreferHevc(): Boolean =
    appState.videoRenderMode != VideoRenderMode.SoftwareSafe && !hevcFallbackActive && !softwareFallbackActive

  suspend fun resolveFreshStreamUrl(
    target: Streamer,
    forceRefresh: Boolean,
    douyuCdnOverride: String? = selectedDouyuCdn,
    huyaCdnOverride: String? = selectedHuyaCdn,
    preferHevcOverride: Boolean = defaultPreferHevc(),
  ): Result<String> {
    return when (target.platform) {
      Platform.Douyu -> suspendRunCatching {
        appState.repo.resolveDouyuStreamUrl(
          roomId = target.roomId,
          quality = selectedDouyuRate,
          cdn = douyuCdnOverride,
          forceRefresh = forceRefresh,
          preferHevc = preferHevcOverride,
        )
      }
      Platform.Huya -> suspendRunCatching {
        appState.repo.resolveHuyaStreamUrl(
          roomId = target.roomId,
          quality = selectedHuyaRate,
          cdn = huyaCdnOverride,
          forceRefresh = forceRefresh,
          preferHevc = preferHevcOverride,
        )
      }
      Platform.Douyin -> suspendRunCatching {
        appState.repo.resolveDouyinStreamUrl(
          webRid = target.roomId,
          desiredQuality = selectedDouyinQuality,
        )
      }
      Platform.Bilibili -> suspendRunCatching {
        appState.repo.resolveBilibiliStreamUrl(
          roomId = target.roomId,
          qn = selectedBilibiliQn,
          preferHevc = preferHevcOverride,
        )
      }
      else -> Result.failure(IllegalStateException("暂不支持的平台：${target.platform.title}"))
    }
  }

  val relayLineCursor = remember(roomSessionKey) { RelayLineCursor() }
  val proactiveRenewIntervalMs = if (streamer?.platform == Platform.Douyu) DOUYU_PROACTIVE_RENEW_MS else 0L

  val seamlessRefreshStreamUrl: suspend (Boolean) -> String? = { rotateLine ->
    val target = streamer
    if (target == null) {
      null
    } else {
      var douyuCdn = selectedDouyuCdn
      var huyaCdn = selectedHuyaCdn
      val cdns = playInfo?.cdns.orEmpty()
      if (cdns.size > 1) {
        if (rotateLine) {
          relayLineCursor.rotationOffset += 1
        }
        val offset = relayLineCursor.rotationOffset
        if (offset > 0) {
          if (target.platform == Platform.Douyu) {
            val baseIdx = cdns.indexOfFirst { it.equals(selectedDouyuCdn, ignoreCase = true) }.coerceAtLeast(0)
            douyuCdn = cdns[(baseIdx + offset) % cdns.size]
          } else if (target.platform == Platform.Huya) {
            val baseIdx = cdns.indexOfFirst { it.equals(selectedHuyaCdn, ignoreCase = true) }.coerceAtLeast(0)
            huyaCdn = cdns[(baseIdx + offset) % cdns.size]
          }
        }
      }
      resolveFreshStreamUrl(
        target = target,
        forceRefresh = true,
        douyuCdnOverride = douyuCdn,
        huyaCdnOverride = huyaCdn,
      ).getOrNull()
    }
  }

  val blockKeywordMatcher by remember {
    derivedStateOf { AhoCorasickMatcher.compile(appState.danmuBlockKeywords) }
  }

  fun startReloadUrl(
    forceRefresh: Boolean,
    resetHevcFallback: Boolean = false,
    resetRelayRotation: Boolean = false,
  ) {
    val s = streamer ?: return
    autoHealJob?.cancel()
    autoHealJob = null
    reloadJob?.cancel()
    reloadJob = null
    autoHealAttempt = 0
    autoHealHint = null
    if (resetHevcFallback) {
      hardwareHevcFailed = false
      hevcFallbackActive = false
    }
    if (resetRelayRotation) {
      relayLineCursor.rotationOffset = 0
    }
    reloadGen += 1
    val myGen = reloadGen
    loading = true
    error = null
    streamerWentOffline = false
    videoReady = false
    reloadJob = scope.launch {
      try {
        resolveFreshStreamUrl(target = s, forceRefresh = forceRefresh)
          .onSuccess { freshUrl ->
            ensureActive()
            if (myGen != reloadGen) return@launch
            url = freshUrl
            reloadNonce += 1
          }
          .onFailure { err ->
            ensureActive()
            if (myGen != reloadGen) return@launch
            error = err.message ?: "获取播放地址失败"
            url = null
          }
      } finally {
        if (myGen == reloadGen) {
          loading = false
        }
      }
    }
  }

  fun manualReloadUrl() {
    startReloadUrl(forceRefresh = true, resetHevcFallback = true, resetRelayRotation = true)
  }

  LaunchedEffect(roomSessionKey) {
    val s = streamer ?: return@LaunchedEffect
    videoAspectRatio = null
    videoReady = false
    playbackStats = StreamPlaybackStats()
    streamerWentOffline = !s.isLive
    if (!s.isLive) {
      loading = false
      error = null
      url = null
      playInfo = null
      return@LaunchedEffect
    }

    url = null
    playInfo = null

    when (s.platform) {
      Platform.Douyu -> {
        launch {
          suspendRunCatching { appState.repo.fetchDouyuPlayInfo(roomId = s.roomId) }
            .onSuccess { playInfo = it }
        }
      }
      Platform.Huya -> {
        launch {
          suspendRunCatching { appState.repo.fetchHuyaPlayInfo(roomId = s.roomId) }
            .onSuccess { playInfo = it }
        }
      }
      else -> Unit
    }

    startReloadUrl(forceRefresh = false)
  }

  // Immediately upgrade stream quality when the user completes Douyu or Bilibili QR login from inside the player!
  var prevDouyuLoggedIn by remember(roomSessionKey) { mutableStateOf(douyuLoggedIn) }
  var prevBilibiliLoggedIn by remember(roomSessionKey) { mutableStateOf(bilibiliLoggedIn) }
  LaunchedEffect(douyuLoggedIn, bilibiliLoggedIn, roomSessionKey) {
    val s = streamer
    val upgradedDouyu = s?.platform == Platform.Douyu && !prevDouyuLoggedIn && douyuLoggedIn
    val upgradedBili = s?.platform == Platform.Bilibili && !prevBilibiliLoggedIn && bilibiliLoggedIn
    prevDouyuLoggedIn = douyuLoggedIn
    prevBilibiliLoggedIn = bilibiliLoggedIn
    if (upgradedDouyu || upgradedBili) {
      if (upgradedDouyu) {
        launch {
          suspendRunCatching { appState.repo.fetchDouyuPlayInfo(roomId = s!!.roomId) }
            .onSuccess { playInfo = it }
        }
      }
      manualReloadUrl()
    }
  }

  // Self-Healing Coordinator: automatically recovers from CDN EOF, expired wsAuth/wsTime tokens, Range errors, and TV MediaCodec freezes!
  fun triggerStreamAutoHeal(reason: String, fallbackErrorMessage: String? = null) {
    val s = streamer ?: return
    if (streamerWentOffline || loading || autoHealJob?.isActive == true) return

    if (reason == "resume_from_background") {
      autoHealAttempt = 0
    }

    if (autoHealAttempt >= MAX_AUTO_HEAL_ATTEMPTS) {
      autoHealHint = null
      autoHealJob = scope.launch {
        val stillLive = suspendRunCatching { appState.repo.fetchLiveStatus(s) }.getOrNull()
        ensureActive()
        if (stillLive == false) {
          streamerWentOffline = true
          error = null
          url = null
        } else {
          error = fallbackErrorMessage ?: "直播流连接中断，请尝试重试或切换备用线路"
          url = null
        }
      }
      return
    }

    val attempt = autoHealAttempt + 1
    autoHealAttempt = attempt

    autoHealJob = scope.launch {
      val backoffMs = when (attempt) {
        1 -> if (reason == "resume_from_background" || reason == "live_eof") 250L else 600L
        2 -> 1_400L
        3 -> 2_400L
        else -> 3_500L
      }

      // Check if streamer actually went offline on live_eof or late retry
      if (reason == "live_eof" || attempt >= 3) {
        val stillLive = suspendRunCatching { appState.repo.fetchLiveStatus(s) }.getOrNull()
        ensureActive()
        if (stillLive == false) {
          autoHealHint = null
          streamerWentOffline = true
          error = null
          url = null
          return@launch
        }
      }

      // Rotate to alternate CDN line on attempt >= 2 when available
      var nextDouyuCdn = selectedDouyuCdn
      var nextHuyaCdn = selectedHuyaCdn
      var switchedCdn = false
      val cdns = playInfo?.cdns.orEmpty()
      if (attempt >= 2 && cdns.size > 1) {
        if (s.platform == Platform.Douyu) {
          val curIdx = cdns.indexOfFirst { it.equals(selectedDouyuCdn, ignoreCase = true) }.coerceAtLeast(0)
          nextDouyuCdn = cdns[(curIdx + 1) % cdns.size]
          selectedDouyuCdn = nextDouyuCdn
          relayLineCursor.rotationOffset = 0
          switchedCdn = true
        } else if (s.platform == Platform.Huya) {
          val curIdx = cdns.indexOfFirst { it.equals(selectedHuyaCdn, ignoreCase = true) }.coerceAtLeast(0)
          nextHuyaCdn = cdns[(curIdx + 1) % cdns.size]
          selectedHuyaCdn = nextHuyaCdn
          relayLineCursor.rotationOffset = 0
          switchedCdn = true
        }
      }

      // 1. Only fall back from HEVC to AVC on actual video decoder freeze (hardware decoder failures also
      // trigger onHardwareVideoDecoderFailed directly); never disable HEVC on transient attempt-1 network errors.
      val wasPreferringHevc = defaultPreferHevc()
      val shouldFallbackToAvc = wasPreferringHevc && reason == "video_decoder_frozen"
      if (shouldFallbackToAvc) {
        hevcFallbackActive = true
      }

      // 2. If the vendor hardware video decoder remains frozen after AVC fallback (e.g. broken Rockchip/Allwinner/MTK OMX),
      // automatically downgrade this playback session to system software video decoding.
      val shouldFallbackToSoftware = !softwareFallbackActive &&
        appState.videoRenderMode != VideoRenderMode.SoftwareSafe &&
        reason == "video_decoder_frozen" && attempt >= 2
      if (shouldFallbackToSoftware) {
        softwareFallbackActive = true
        hevcFallbackActive = true
      }

      // Hard-reset MediaCodec/AudioTrack instance if hardware decoder froze, HDMI ARC audio failed, or on attempt 3.
      val resetCodec = reason == "video_decoder_frozen" || reason == "audio_track_error" || shouldFallbackToSoftware || attempt == 3
      autoHealHint = when {
        reason == "resume_from_background" -> "正在同步最新直播画面…"
        reason == "audio_track_error" -> "正在重置音频输出并重连 ($attempt/$MAX_AUTO_HEAL_ATTEMPTS)…"
        shouldFallbackToSoftware -> "硬件解码异常，正在自动切换兼容软解 ($attempt/$MAX_AUTO_HEAL_ATTEMPTS)…"
        shouldFallbackToAvc || hardwareHevcFailed -> "正在自动切换 AVC 兼容流重连 ($attempt/$MAX_AUTO_HEAL_ATTEMPTS)…"
        resetCodec -> "正在重置解码器并重连 ($attempt/$MAX_AUTO_HEAL_ATTEMPTS)…"
        switchedCdn -> "正在自动切换备用线路 ($attempt/$MAX_AUTO_HEAL_ATTEMPTS)…"
        else -> "直播流波动，正在自动重连 ($attempt/$MAX_AUTO_HEAL_ATTEMPTS)…"
      }

      delay(backoffMs)
      if (resetCodec) {
        codecResetGeneration += 1
      }

      resolveFreshStreamUrl(
        target = s,
        forceRefresh = true,
        douyuCdnOverride = nextDouyuCdn,
        huyaCdnOverride = nextHuyaCdn,
        preferHevcOverride = defaultPreferHevc(),
      ).onSuccess { freshUrl ->
        ensureActive()
        error = null
        url = freshUrl
        reloadNonce += 1
      }.onFailure { err ->
        ensureActive()
        if (attempt >= MAX_AUTO_HEAL_ATTEMPTS) {
          autoHealHint = null
          error = err.message ?: fallbackErrorMessage ?: "直播重连失败"
          url = null
        } else {
          autoHealJob = null
          triggerStreamAutoHeal(reason = "resolve_retry", fallbackErrorMessage = err.message)
        }
      }
    }
  }

  fun onPlaybackHealthy() {
    autoHealAttempt = 0
    autoHealHint = null
    error = null
    if (!hardwareHevcFailed && !softwareFallbackActive && appState.videoRenderMode != VideoRenderMode.SoftwareSafe) {
      hevcFallbackActive = false
    }
  }

  fun handlePlayerError(errMsg: String) {
    if (errMsg.startsWith("__retry_http__:")) {
      error = null
      url = errMsg.removePrefix("__retry_http__:")
      reloadNonce += 1
      return
    }
    triggerStreamAutoHeal(reason = "player_error", fallbackErrorMessage = errMsg)
  }

  BoxWithConstraints(
    modifier = Modifier
      .fillMaxSize()
      .then(modifier),
  ) {
    val isPortraitLayout = maxHeight >= maxWidth
    val isLandscapeLayout = !isPortraitLayout

    val effectiveAspect = videoAspectRatio?.takeIf { it > 0f }
    val isVideoAspectKnown = effectiveAspect != null
    val layoutAspect = effectiveAspect ?: (16f / 9f)
    val isVerticalVideo = isVideoAspectKnown && (effectiveAspect!! < 1f)
    val isHorizontalVideo = isVideoAspectKnown && !isVerticalVideo
    val verticalFullBleed = !isTv && !fullscreen && isVerticalVideo

    val collectMobileChatHistory = !isTv && !fullscreen && !verticalFullBleed
    val collectMobileChatHistoryLatest by rememberUpdatedState(collectMobileChatHistory)

    LaunchedEffect(roomSessionKey, danmakuEnabled, url != null) {
      val s = streamer ?: return@LaunchedEffect
      if (!danmakuEnabled || url == null) {
        danmakuEngine.clear()
        return@LaunchedEffect
      }
      val flow = when (s.platform) {
        Platform.Douyu -> appState.repo.observeDouyuDanmaku(s.roomId)
        Platform.Huya -> appState.repo.observeHuyaDanmaku(s.roomId)
        Platform.Douyin -> appState.repo.observeDouyinDanmaku(s.roomId)
        Platform.Bilibili -> appState.repo.observeBilibiliDanmaku(s.roomId)
        else -> null
      } ?: return@LaunchedEffect

      danmakuEngine.collectFrom(
        flow = flow,
        keywordMatcherProvider = { blockKeywordMatcher },
        collectChatHistoryProvider = { collectMobileChatHistoryLatest },
        enableChatHistoryFlusher = !isTv,
      )
    }

    if (isTv) {
      FullscreenEffect(
        enabled = true,
        lockLandscape = false,
        exitToPortrait = false,
      )

      PlatformBackHandler(enabled = true) {
        when {
          tvOsdMode == TvOsdMode.ControlsDock && tvOsdExpandedSection != TvOsdSection.None -> {
            tvOsdRestoreSection = tvOsdExpandedSection
            tvOsdExpandedSection = TvOsdSection.None
            tvOsdRestoreSignal += 1
            tvOsdInteractionTick += 1
          }
          tvOsdMode != TvOsdMode.Hidden -> {
            tvOsdMode = TvOsdMode.Hidden
            tvOsdExpandedSection = TvOsdSection.None
            scope.launch {
              withFrameNanos { }
              delay(35)
              runCatching { videoFocusRequester.requestFocus() }
            }
          }
          else -> {
            appState.playerFullscreen = false
            appState.back()
          }
        }
      }

      LaunchedEffect(roomSessionKey, tvOsdMode, error, streamerWentOffline) {
        if ((error != null || streamerWentOffline) && tvOsdMode == TvOsdMode.Hidden) {
          tvStatusCardHasFocus = false
          repeat(12) { attempt ->
            withFrameNanos { }
            if (tvStatusCardHasFocus) return@LaunchedEffect
            runCatching { errorRetryFocusRequester.requestFocus() }
            withFrameNanos { }
            if (tvStatusCardHasFocus) return@LaunchedEffect
            delay(if (attempt < 5) 20L else 35L)
          }
        } else if (tvOsdMode == TvOsdMode.Hidden) {
          withFrameNanos { }
          delay(35)
          runCatching { videoFocusRequester.requestFocus() }
        }
      }

      // Adjacent-channel metadata pre-warming (zero video data): caches Douyu/Huya session & room sign
      // for next/previous channels after 3.5s healthy playback OR when opening the Channel Drawer, cutting zapping latency by ~400ms!
      LaunchedEffect(roomSessionKey, tvOsdMode == TvOsdMode.ChannelDrawer, videoReady) {
        val list = appState.playerPlaylist
        val cur = streamer ?: return@LaunchedEffect
        if (list.size <= 1) return@LaunchedEffect
        if (tvOsdMode != TvOsdMode.ChannelDrawer) {
          if (!videoReady) return@LaunchedEffect
          delay(3_500L)
        }
        val curIdx = list.indexOfFirst { it.platform == cur.platform && it.roomId == cur.roomId }
        if (curIdx < 0) return@LaunchedEffect
        val neighbors = buildList {
          val next = list[(curIdx + 1) % list.size]
          if (next.roomId != cur.roomId || next.platform != cur.platform) add(next)
          if (list.size >= 3) {
            val prev = list[(curIdx - 1 + list.size) % list.size]
            if (prev.roomId != cur.roomId || prev.platform != cur.platform) add(prev)
          }
        }
        withContext(Dispatchers.IO) {
          for (neighbor in neighbors) {
            if (!neighbor.isLive) continue
            when (neighbor.platform) {
              Platform.Douyu -> suspendRunCatching { appState.repo.fetchDouyuPlayInfo(neighbor.roomId) }
              Platform.Huya -> suspendRunCatching { appState.repo.fetchHuyaPlayInfo(neighbor.roomId) }
              else -> Unit
            }
          }
        }
      }

      val qualityOptions = remember(
        streamer?.platform,
        playInfo,
        selectedDouyuRate,
        selectedHuyaRate,
        selectedDouyinQuality,
        selectedBilibiliQn,
      ) {
        when (streamer?.platform) {
          Platform.Douyu -> {
            val base = listOf("自动" to null) + playInfo?.variants.orEmpty().map { it.name to it.rate.toString() }
            base.map { (label, v) ->
              TvQualityOption(
                label = label,
                selected = v == selectedDouyuRate,
                onSelect = {
                  selectedDouyuRate = v
                  manualReloadUrl()
                },
              )
            }
          }
          Platform.Huya -> {
            val base = listOf("原画自动" to null) + playInfo?.variants.orEmpty().map { it.name to it.rate.toString() }
            base.map { (label, v) ->
              TvQualityOption(
                label = label,
                selected = v == selectedHuyaRate,
                onSelect = {
                  selectedHuyaRate = v
                  manualReloadUrl()
                },
              )
            }
          }
          Platform.Douyin -> {
            val base = listOf(
              "自动" to null,
              "原画" to "ORIGIN",
              "超清" to "FULL_HD1",
              "高清" to "HD1",
              "标清" to "SD1",
            )
            base.map { (label, v) ->
              TvQualityOption(
                label = label,
                selected = v == selectedDouyinQuality,
                onSelect = {
                  selectedDouyinQuality = v
                  manualReloadUrl()
                },
              )
            }
          }
          Platform.Bilibili -> {
            val base = listOf(
              "自动最高" to null,
              "杜比" to 30000,
              "4K" to 20000,
              "2K" to 15000,
              "原画" to 10000,
              "蓝光" to 400,
              "超清" to 250,
              "高清" to 150,
              "流畅" to 80,
            )
            base.map { (label, v) ->
              TvQualityOption(
                label = label,
                selected = v == selectedBilibiliQn,
                onSelect = {
                  selectedBilibiliQn = v
                  manualReloadUrl()
                },
              )
            }
          }
          else -> emptyList()
        }
      }

      val lineOptions = remember(streamer?.platform, playInfo, selectedDouyuCdn, selectedHuyaCdn) {
        when (streamer?.platform) {
          Platform.Douyu -> {
            val cdns = playInfo?.cdns.orEmpty()
            if (cdns.isEmpty()) emptyList()
            else (listOf("自动" to null) + cdns.map { it.uppercase() to it }).map { (label, v) ->
              TvQualityOption(
                label = label,
                selected = v == selectedDouyuCdn,
                onSelect = {
                  selectedDouyuCdn = v
                  relayLineCursor.rotationOffset = 0
                  manualReloadUrl()
                },
              )
            }
          }
          Platform.Huya -> {
            val cdns = playInfo?.cdns.orEmpty()
            if (cdns.isEmpty()) emptyList()
            else (listOf("自动" to null) + cdns.map { it.uppercase() to it }).map { (label, v) ->
              TvQualityOption(
                label = label,
                selected = v == selectedHuyaCdn,
                onSelect = {
                  selectedHuyaCdn = v
                  relayLineCursor.rotationOffset = 0
                  manualReloadUrl()
                },
              )
            }
          }
          else -> emptyList()
        }
      }

      val currentQualityLabel = qualityOptions.firstOrNull { it.selected }?.label ?: "自动"
      val currentLineLabel = lineOptions.firstOrNull { it.selected }?.label ?: "自动"

      fun openTvChannelDrawer() {
        tvOsdExpandedSection = TvOsdSection.None
        tvOsdMode = TvOsdMode.ChannelDrawer
        tvOsdFocusSignal += 1
        tvOsdInteractionTick += 1
      }

      fun openTvControlsDock() {
        tvOsdExpandedSection = TvOsdSection.None
        tvOsdMode = TvOsdMode.ControlsDock
        tvOsdFocusSignal += 1
        tvOsdInteractionTick += 1
      }

      fun closeTvOsd() {
        tvOsdMode = TvOsdMode.Hidden
        tvOsdExpandedSection = TvOsdSection.None
        scope.launch {
          delay(40)
          runCatching { videoFocusRequester.requestFocus() }
        }
      }

      fun stepTvChannel(delta: Int): Boolean {
        val list = appState.playerPlaylist
        if (list.size <= 1) return false
        val cur = streamer
        val curIdx = if (cur == null) 0 else list.indexOfFirst { it.platform == cur.platform && it.roomId == cur.roomId }.coerceAtLeast(0)
        val nextIdx = (curIdx + delta + list.size) % list.size
        tvOsdExpandedSection = TvOsdSection.None
        appState.switchChannelInPlayer(list[nextIdx])
        return true
      }

      val isVideoBackdropFocusable = tvOsdMode == TvOsdMode.Hidden && error == null && !streamerWentOffline

      Box(
        modifier = Modifier
          .fillMaxSize()
          .background(Color.Black)
          .onPreviewKeyEvent { event ->
            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false

            // Physical TV remote Channel+/Channel- (and PageUp/PageDown) directly zap channels anytime!
            when (event.key) {
              Key.ChannelUp, Key.PageUp -> if (stepTvChannel(-1)) return@onPreviewKeyEvent true
              Key.ChannelDown, Key.PageDown -> if (stepTvChannel(+1)) return@onPreviewKeyEvent true
              Key.Escape -> {
                when {
                  tvOsdMode == TvOsdMode.ControlsDock && tvOsdExpandedSection != TvOsdSection.None -> {
                    tvOsdRestoreSection = tvOsdExpandedSection
                    tvOsdExpandedSection = TvOsdSection.None
                    tvOsdRestoreSignal += 1
                    tvOsdInteractionTick += 1
                  }
                  tvOsdMode != TvOsdMode.Hidden -> closeTvOsd()
                  else -> {
                    appState.playerFullscreen = false
                    appState.back()
                  }
                }
                return@onPreviewKeyEvent true
              }
              else -> Unit
            }

            val isMenuOrInfoKey = event.key == Key.Menu ||
              event.key == Key.Info ||
              event.key == Key.Guide ||
              event.key == Key.Settings ||
              event.key == Key.Bookmark

            when (tvOsdMode) {
              TvOsdMode.ChannelDrawer -> {
                tvOsdInteractionTick += 1
                when {
                  event.key == Key.DirectionRight || isMenuOrInfoKey -> {
                    openTvControlsDock()
                    return@onPreviewKeyEvent true
                  }
                  event.key == Key.DirectionLeft -> {
                    closeTvOsd()
                    return@onPreviewKeyEvent true
                  }
                  else -> return@onPreviewKeyEvent false
                }
              }
              TvOsdMode.ControlsDock -> {
                tvOsdInteractionTick += 1
                if (isMenuOrInfoKey) {
                  closeTvOsd()
                  return@onPreviewKeyEvent true
                }
                return@onPreviewKeyEvent false
              }
              TvOsdMode.Hidden -> Unit
            }

            // When error/offline card is visible, let D-pad navigate its retry buttons directly
            if (error != null || streamerWentOffline) return@onPreviewKeyEvent false

            when {
              event.key == Key.DirectionDown -> {
                openTvChannelDrawer()
                true
              }
              isMenuOrInfoKey ||
                event.key == Key.DirectionCenter ||
                event.key == Key.Enter ||
                event.key == Key.NumPadEnter ||
                event.key == Key.DirectionUp ||
                event.key == Key.DirectionLeft ||
                event.key == Key.DirectionRight ||
                event.key == Key.MediaPlayPause ||
                event.key == Key.MediaPlay ||
                event.key == Key.MediaPause ||
                event.key == Key.Spacebar
              -> {
                openTvControlsDock()
                true
              }
              else -> false
            }
          },
      ) {
        Box(
          modifier = Modifier
            .fillMaxSize()
            .focusRequester(videoFocusRequester)
            .focusProperties { canFocus = isVideoBackdropFocusable }
            .focusable(enabled = isVideoBackdropFocusable)
            .pointerInput(tvOsdMode) {
              detectTapGestures(
                onTap = {
                  if (tvOsdMode != TvOsdMode.Hidden) {
                    closeTvOsd()
                  } else {
                    openTvControlsDock()
                  }
                },
              )
            },
        ) {
          val activeUrl = url
          if (activeUrl != null) {
            StreamPlayer(
              url = activeUrl,
              fullscreen = true,
              liveMode = true,
              scaleMode = videoScaleMode,
              sharpenMode = appState.videoSharpenMode,
              renderMode = appState.videoRenderMode,
              forceSoftwareDecode = softwareFallbackActive,
              reloadNonce = reloadNonce,
              codecResetGeneration = codecResetGeneration,
              proactiveRenewIntervalMs = proactiveRenewIntervalMs,
              refreshStreamUrl = seamlessRefreshStreamUrl,
              onBufferingChanged = { buffering ->
                isBuffering = buffering
                if (!buffering) autoHealHint = null
              },
              onVideoAspectRatioChanged = {
                videoAspectRatio = it
                if (it != null && it > 0f) videoReady = true
              },
              onPlaybackStatsChanged = { playbackStats = it },
              onSharpenAutoDisabled = { appState.updateVideoSharpenMode(VideoSharpenMode.Off) },
              onHardwareVideoDecoderFailed = {
                hardwareHevcFailed = true
                hevcFallbackActive = true
              },
              onStallDetected = { reason -> triggerStreamAutoHeal(reason = reason) },
              onHealthyPlayback = ::onPlaybackHealthy,
              onError = ::handlePlayerError,
              modifier = Modifier.fillMaxSize(),
            )
          }
        }

        if (danmakuEnabled && url != null && error == null && !streamerWentOffline) {
          CanvasDanmakuOverlay(
            engineState = danmakuEngine,
            showUser = false,
            areaFraction = appState.danmakuAreaFraction,
            textScale = appState.landscapeDanmakuFontScale,
            opacity = appState.danmakuOpacity,
            modifier = Modifier
              .fillMaxSize()
              .padding(horizontal = 16.dp, vertical = 12.dp),
          )
        }

        if (streamer == null || streamerWentOffline || error != null || loading || (isBuffering && url != null) || autoHealHint != null) {
          Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
          ) {
            when {
              streamer == null -> {
                TvStatusBadge(title = "未选择直播间")
              }
              streamerWentOffline -> {
                TvStatusCard(
                  title = "主播当前未开播",
                  subtitle = "${streamer.name} 暂时不在直播中或刚刚下播",
                  primaryLabel = "返回列表",
                  onPrimary = { appState.back() },
                  secondaryLabel = if (appState.playerPlaylist.size > 1) "切换其他直播间" else null,
                  onSecondary = if (appState.playerPlaylist.size > 1) {
                    { openTvChannelDrawer() }
                  } else {
                    null
                  },
                  focusRequester = errorRetryFocusRequester,
                  onCardFocusChanged = { tvStatusCardHasFocus = it },
                )
              }
              error != null -> {
                TvStatusCard(
                  title = "播放连接中断",
                  subtitle = error!!,
                  primaryLabel = "立即重连",
                  onPrimary = { manualReloadUrl() },
                  secondaryLabel = "打开播控选台/换线",
                  onSecondary = { openTvControlsDock() },
                  focusRequester = errorRetryFocusRequester,
                  onCardFocusChanged = { tvStatusCardHasFocus = it },
                )
              }
              autoHealHint != null -> {
                CenteredLoadingIndicator(label = autoHealHint!!)
              }
              loading || isBuffering -> {
                CenteredLoadingIndicator(
                  label = if (loading) "正在解析直播源" else "正在缓冲画面",
                )
              }
            }
          }
        }

        val qualityLimitHint: String? = when (streamer?.platform) {
          Platform.Douyu -> if (!douyuLoggedIn && (url?.contains("_4000") == true || (playbackStats.bitrateKbps in 200..4400 && playbackStats.height >= 1080))) {
            "未登录限4M"
          } else {
            null
          }
          Platform.Bilibili -> if (!bilibiliLoggedIn) "未登录限超清" else null
          else -> null
        }
        val loginActionLabel: String? = when (streamer?.platform) {
          Platform.Douyu -> if (!douyuLoggedIn) "斗鱼扫码解锁原画" else null
          Platform.Bilibili -> if (!bilibiliLoggedIn) "B站扫码解锁原画" else null
          else -> null
        }
        val loginAction: (() -> Unit)? = when (streamer?.platform) {
          Platform.Douyu -> if (!douyuLoggedIn) onOpenDouyuLogin else null
          Platform.Bilibili -> if (!bilibiliLoggedIn) onOpenBilibiliLogin else null
          else -> null
        }

        val playlistTitle = remember(appState.playerPlaylist, appState.followedKeySet, streamer?.platform) {
          val list = appState.playerPlaylist
          val allFromFollow = list.isNotEmpty() && list.all { appState.followedKeySet.contains(appState.streamerKey(it)) }
          when {
            allFromFollow -> "关注频道 · 直播中"
            streamer != null -> "${streamer.platform.title} · 同分区直播"
            else -> "正在直播"
          }
        }

        TvPlayerOsd(
          osdMode = tvOsdMode,
          bannerOnlyVisible = tvBannerOnlyVisible && error == null,
          focusRequestSignal = tvOsdFocusSignal,
          expandedSection = tvOsdExpandedSection,
          onExpandedSectionChange = {
            tvOsdExpandedSection = it
            tvOsdInteractionTick += 1
          },
          onOpenChannelDrawer = { openTvChannelDrawer() },
          onOpenControlsDock = { openTvControlsDock() },
          streamer = streamer,
          followed = streamer?.let(appState::isFollowed) == true,
          onToggleFollow = { streamer?.let(appState::toggleFollow) },
          playbackStats = playbackStats,
          currentQualityLabel = currentQualityLabel,
          qualityOptions = qualityOptions,
          currentLineLabel = currentLineLabel,
          lineOptions = lineOptions,
          danmakuEnabled = danmakuEnabled,
          onToggleDanmaku = { danmakuEnabled = !danmakuEnabled },
          danmakuFontScale = appState.landscapeDanmakuFontScale,
          onUpdateDanmakuFontScale = { appState.updateLandscapeDanmakuFontScale(it) },
          danmakuOpacity = appState.danmakuOpacity,
          onUpdateDanmakuOpacity = { appState.updateDanmakuOpacity(it) },
          danmakuAreaFraction = appState.danmakuAreaFraction,
          onUpdateDanmakuAreaFraction = { appState.updateDanmakuAreaFraction(it) },
          scaleMode = videoScaleMode,
          onSelectScaleMode = { videoScaleMode = it },
          sharpenMode = appState.videoSharpenMode,
          onSelectSharpenMode = { appState.updateVideoSharpenMode(it) },
          renderMode = appState.videoRenderMode,
          onSelectRenderMode = { mode ->
            val prevSoft = appState.videoRenderMode == VideoRenderMode.SoftwareSafe
            val nextSoft = mode == VideoRenderMode.SoftwareSafe
            appState.updateVideoRenderMode(mode)
            hardwareHevcFailed = false
            hevcFallbackActive = false
            softwareFallbackActive = false
            if (prevSoft != nextSoft) {
              manualReloadUrl()
            }
          },
          overscanSafeArea = appState.tvOverscanSafeArea,
          restoreDockSection = tvOsdRestoreSection,
          restoreDockSectionSignal = tvOsdRestoreSignal,
          qualityLimitHint = qualityLimitHint,
          loginActionLabel = loginActionLabel,
          onLoginAction = loginAction,
          playlistTitle = playlistTitle,
          playlist = appState.playerPlaylist,
          onSelectChannel = { nextStreamer ->
            appState.switchChannelInPlayer(nextStreamer)
            closeTvOsd()
          },
          onReload = { manualReloadUrl() },
          onExitPlayer = {
            appState.playerFullscreen = false
            appState.back()
          },
        )
      }
      return@BoxWithConstraints
    }

    // ==================== Mobile & Tablet Touch Player Experience ====================
    val sysCtrl = rememberPlayerSystemController()
    DisposableEffect(sysCtrl) {
      onDispose {
        sysCtrl.resetBrightness()
      }
    }

    FullscreenEffect(
      enabled = fullscreen,
      lockLandscape = fullscreenEntry == FullscreenEntry.Manual,
      exitToPortrait = fullscreenEntry == FullscreenEntry.ManualOff,
    )
    PlatformBackHandler(enabled = fullscreen) {
      fullscreen = false
      fullscreenEntry = if (isLandscapeLayout) FullscreenEntry.ManualOff else FullscreenEntry.None
    }

    val settingsStreamer = streamer
    val showSettingsSheet = showSettings && settingsStreamer != null

    val settingsContent: @Composable () -> Unit = settingsContent@{
      val s = settingsStreamer ?: return@settingsContent
      Column(
        modifier = Modifier
          .padding(horizontal = 16.dp, vertical = 10.dp)
          .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        Text("播放设置", style = MaterialTheme.typography.titleMedium)

        if (s.platform == Platform.Douyu || s.platform == Platform.Huya || s.platform == Platform.Douyin || s.platform == Platform.Bilibili) {
          Text("画质", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f))
          when (s.platform) {
            Platform.Douyu -> {
              RowWrap(
                items = listOf("自动" to null) + (playInfo?.variants.orEmpty().map { it.name to it.rate.toString() }),
                selected = selectedDouyuRate,
                onSelect = {
                  selectedDouyuRate = it
                  manualReloadUrl()
                },
              )
            }
            Platform.Huya -> {
              RowWrap(
                items = listOf("原画自动" to null) + (playInfo?.variants.orEmpty().map { it.name to it.rate.toString() }),
                selected = selectedHuyaRate,
                onSelect = {
                  selectedHuyaRate = it
                  manualReloadUrl()
                },
              )
            }
            Platform.Douyin -> {
              RowWrap(
                items = listOf(
                  "自动" to null,
                  "原画" to "ORIGIN",
                  "超清" to "FULL_HD1",
                  "高清" to "HD1",
                  "标清" to "SD1",
                ),
                selected = selectedDouyinQuality,
                onSelect = {
                  selectedDouyinQuality = it
                  manualReloadUrl()
                },
              )
            }
            Platform.Bilibili -> {
              RowWrapInt(
                items = listOf(
                  "自动最高" to null,
                  "杜比" to 30000,
                  "4K" to 20000,
                  "2K" to 15000,
                  "原画" to 10000,
                  "蓝光" to 400,
                  "超清" to 250,
                  "高清" to 150,
                  "流畅" to 80,
                ),
                selected = selectedBilibiliQn,
                onSelect = {
                  selectedBilibiliQn = it
                  manualReloadUrl()
                },
              )
            }
            else -> Unit
          }
        }

        if ((s.platform == Platform.Douyu || s.platform == Platform.Huya) && !playInfo?.cdns.isNullOrEmpty()) {
          Text("线路", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f))
          val selectedCdn = if (s.platform == Platform.Douyu) selectedDouyuCdn else selectedHuyaCdn
          RowWrap(
            items = listOf("自动" to null) + (playInfo?.cdns.orEmpty().map { it to it }),
            selected = selectedCdn,
            onSelect = {
              if (s.platform == Platform.Douyu) selectedDouyuCdn = it else selectedHuyaCdn = it
              relayLineCursor.rotationOffset = 0
              manualReloadUrl()
            },
          )
        }

        Text("播放兼容（过曝切色彩防过曝，绿屏/黑屏切兼容软解）", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f))
        RowWrap(
          items = VideoRenderMode.entries.map { it.label to it.name },
          selected = appState.videoRenderMode.name,
          onSelect = { name ->
            val mode = VideoRenderMode.entries.firstOrNull { it.name == name } ?: VideoRenderMode.Auto
            val prevSoft = appState.videoRenderMode == VideoRenderMode.SoftwareSafe
            val nextSoft = mode == VideoRenderMode.SoftwareSafe
            appState.updateVideoRenderMode(mode)
            hardwareHevcFailed = false
            hevcFallbackActive = false
            softwareFallbackActive = false
            if (prevSoft != nextSoft) {
              manualReloadUrl()
            }
          },
        )

        Text("画质增强 (默认关·保60fps)", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f))
        RowWrap(
          items = VideoSharpenMode.entries.map { it.label to it.name },
          selected = appState.videoSharpenMode.name,
          onSelect = { name ->
            val mode = VideoSharpenMode.entries.firstOrNull { it.name == name } ?: VideoSharpenMode.Off
            appState.updateVideoSharpenMode(mode)
          },
        )

        if (s.platform == Platform.Douyu && !douyuLoggedIn) {
          CategoryPill(
            label = "斗鱼扫码登录解锁 8M/10M 原画",
            selected = true,
            onClick = {
              showSettings = false
              onOpenDouyuLogin()
            },
          )
        } else if (s.platform == Platform.Bilibili && !bilibiliLoggedIn) {
          CategoryPill(
            label = "B站扫码登录解锁原画/4K",
            selected = true,
            onClick = {
              showSettings = false
              onOpenBilibiliLogin()
            },
          )
        }

        Text("弹幕", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f))
        RowWrap(
          items = listOf("开" to "on", "关" to "off"),
          selected = if (danmakuEnabled) "on" else "off",
          onSelect = { danmakuEnabled = it == "on" },
        )

        Text("弹幕字体大小", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f))
        RowWrapFloat(
          items = listOf(
            "小" to 0.90f,
            "中" to 1.00f,
            "大" to 1.15f,
          ),
          selected = appState.danmakuFontScale,
          onSelect = { appState.updateDanmakuFontScale(it) },
        )

        Text("弹幕透明度", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f))
        RowWrapFloat(
          items = listOf(
            "100%" to 1.00f,
            "80%" to 0.85f,
            "60%" to 0.70f,
            "40%" to 0.55f,
          ),
          selected = appState.danmakuOpacity,
          onSelect = { appState.updateDanmakuOpacity(it) },
        )

        Text("弹幕显示区域", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f))
        RowWrapFloat(
          items = listOf(
            "上1/4" to 0.25f,
            "上1/2" to 0.5f,
            "上3/4" to 0.75f,
            "全屏" to 1.0f,
          ),
          selected = appState.danmakuAreaFraction,
          onSelect = { appState.updateDanmakuAreaFraction(it) },
        )

        if (isLandscapeLayout) {
          Text("横屏弹幕字体", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f))
          RowWrapFloat(
            items = listOf(
              "小" to 1.0f,
              "中" to 1.15f,
              "大" to 1.30f,
              "特大" to 1.45f,
            ),
            selected = appState.landscapeDanmakuFontScale,
            onSelect = { appState.updateLandscapeDanmakuFontScale(it) },
          )
        }

        Spacer(modifier = Modifier.height(10.dp))
      }
    }

    PlatformBackHandler(enabled = showSettingsSheet) { showSettings = false }

    val showFullPageLoading = !fullscreen &&
      !verticalFullBleed &&
      !streamerWentOffline &&
      streamer?.isLive == true &&
      url == null &&
      error == null &&
      loading

    LaunchedEffect(isLandscapeLayout) {
      if (isLandscapeLayout && !fullscreen && fullscreenEntry != FullscreenEntry.ManualOff) {
        fullscreen = true
        fullscreenEntry = FullscreenEntry.Auto
      } else if (!isLandscapeLayout && fullscreenEntry == FullscreenEntry.Auto) {
        fullscreen = false
        fullscreenEntry = FullscreenEntry.None
      } else if (!isLandscapeLayout && fullscreenEntry == FullscreenEntry.ManualOff) {
        fullscreenEntry = FullscreenEntry.None
      }
    }

    val content: @Composable () -> Unit = {
      Column(
        modifier = Modifier
          .fillMaxSize()
          .then(if (fullscreen) Modifier.background(Color.Black) else Modifier),
      ) {
        if (!fullscreen && !verticalFullBleed) {
          PlayerHeader(
            streamer = streamer,
            onBack = appState::back,
            followed = streamer?.let(appState::isFollowed) == true,
            onToggleFollow = { s -> appState.toggleFollow(s) },
            modifier = Modifier.fillMaxWidth(),
          )
          Spacer(modifier = Modifier.height(10.dp))
        }

        if (showFullPageLoading) {
          Box(
            modifier = Modifier
              .fillMaxWidth()
              .weight(1f),
            contentAlignment = Alignment.Center,
          ) {
            CenteredLoadingIndicator()
          }
          return@Column
        }

        val videoSurfaceModifier = if (fullscreen || verticalFullBleed) {
          Modifier.fillMaxSize()
        } else {
          Modifier.fillMaxWidth().aspectRatio(layoutAspect)
        }

        val canShowDanmaku = danmakuEnabled &&
          isVideoAspectKnown &&
          videoReady &&
          url != null &&
          !loading &&
          error == null &&
          !streamerWentOffline

        var mobileHudVisible by remember { mutableStateOf(true) }
        var mobileHudTick by remember { mutableIntStateOf(0) }
        var gestureHudText by remember { mutableStateOf<String?>(null) }
        var gestureHudNonce by remember { mutableIntStateOf(0) }

        LaunchedEffect(fullscreen, verticalFullBleed, mobileHudVisible, mobileHudTick) {
          if ((fullscreen || verticalFullBleed) && mobileHudVisible) {
            delay(4_200L)
            mobileHudVisible = false
          }
        }

        LaunchedEffect(gestureHudNonce) {
          if (gestureHudNonce <= 0) return@LaunchedEffect
          delay(1_100L)
          gestureHudText = null
        }

        Surface(
          shape = RoundedCornerShape(0.dp),
          color = Color.Black,
          modifier = videoSurfaceModifier,
        ) {
          Box(
            modifier = Modifier
              .fillMaxSize()
              .pointerInput(fullscreen, verticalFullBleed) {
                detectTapGestures(
                  onTap = {
                    mobileHudVisible = !mobileHudVisible
                    if (mobileHudVisible) mobileHudTick += 1
                  },
                  onDoubleTap = {
                    danmakuEnabled = !danmakuEnabled
                    gestureHudText = if (danmakuEnabled) "弹幕：开启" else "弹幕：关闭"
                    gestureHudNonce += 1
                  },
                )
              }
              .then(
                if (fullscreen || verticalFullBleed) {
                  Modifier.pointerInput(Unit) {
                    var adjustBrightness = false
                    var startValue = 0.5f
                    var accumDy = 0f
                    detectVerticalDragGestures(
                      onDragStart = { startOffset ->
                        adjustBrightness = startOffset.x < size.width * 0.5f
                        startValue = if (adjustBrightness) sysCtrl.getBrightness() else sysCtrl.getVolume()
                        accumDy = 0f
                      },
                      onVerticalDrag = { change, dragAmount ->
                        change.consume()
                        accumDy += dragAmount
                        val heightPx = size.height.coerceAtLeast(1).toFloat()
                        val delta = (-accumDy / (heightPx * 0.72f))
                        val next = (startValue + delta).coerceIn(0f, 1f)
                        val pct = (next * 100f).toInt().coerceIn(0, 100)
                        if (adjustBrightness) {
                          sysCtrl.setBrightness(next.coerceAtLeast(0.02f))
                          gestureHudText = "亮度  $pct%"
                        } else {
                          sysCtrl.setVolume(next)
                          gestureHudText = "音量  $pct%"
                        }
                        gestureHudNonce += 1
                      },
                    )
                  }
                } else {
                  Modifier
                },
              ),
          ) {
            if (url != null && !streamerWentOffline) {
              StreamPlayer(
                url = url!!,
                fullscreen = fullscreen,
                liveMode = true,
                scaleMode = if (verticalFullBleed) VideoScaleMode.CropZoom else videoScaleMode,
                sharpenMode = appState.videoSharpenMode,
                renderMode = appState.videoRenderMode,
                forceSoftwareDecode = softwareFallbackActive,
                reloadNonce = reloadNonce,
                codecResetGeneration = codecResetGeneration,
                proactiveRenewIntervalMs = proactiveRenewIntervalMs,
                refreshStreamUrl = seamlessRefreshStreamUrl,
                onBufferingChanged = { buffering ->
                  isBuffering = buffering
                  if (!buffering) autoHealHint = null
                },
                onVideoAspectRatioChanged = {
                  videoAspectRatio = it
                  if (it != null && it > 0f) videoReady = true
                },
                onPlaybackStatsChanged = { playbackStats = it },
                onSharpenAutoDisabled = { appState.updateVideoSharpenMode(VideoSharpenMode.Off) },
                onHardwareVideoDecoderFailed = {
                  hardwareHevcFailed = true
                  hevcFallbackActive = true
                },
                onStallDetected = { reason -> triggerStreamAutoHeal(reason = reason) },
                onHealthyPlayback = ::onPlaybackHealthy,
                onError = ::handlePlayerError,
                modifier = Modifier.fillMaxSize(),
              )
            } else {
              Box(
                modifier = Modifier
                  .fillMaxSize()
                  .padding(16.dp),
                contentAlignment = Alignment.Center,
              ) {
                when {
                  streamer == null -> {
                    Text(
                      text = "未选择直播间",
                      style = MaterialTheme.typography.titleMedium,
                      color = Color.White.copy(alpha = 0.9f),
                    )
                  }
                  streamerWentOffline || !streamer.isLive -> {
                    Text(
                      text = "主播未开播",
                      style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Black),
                      color = Color.White.copy(alpha = 0.92f),
                    )
                  }
                  loading -> {
                    CircularProgressIndicator(
                      color = Color.White.copy(alpha = 0.85f),
                      strokeWidth = 3.dp,
                    )
                  }
                  error != null -> {
                    Column(
                      horizontalAlignment = Alignment.CenterHorizontally,
                      verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                      Text(
                        text = error!!,
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.White.copy(alpha = 0.9f),
                        textAlign = TextAlign.Center,
                      )
                      CategoryPill(
                        label = "点击重连",
                        selected = true,
                        onClick = { manualReloadUrl() },
                      )
                    }
                  }
                }
              }
            }

            if (autoHealHint != null && url != null) {
              Box(
                modifier = Modifier
                  .align(Alignment.Center)
                  .padding(16.dp),
              ) {
                CenteredLoadingIndicator(label = autoHealHint!!)
              }
            }

            if (verticalFullBleed && mobileHudVisible) {
              PlayerHeader(
                streamer = streamer,
                onBack = appState::back,
                followed = streamer?.let(appState::isFollowed) == true,
                onToggleFollow = { s -> appState.toggleFollow(s) },
                modifier = Modifier
                  .align(Alignment.TopStart)
                  .fillMaxWidth(),
              )
            }

            if (canShowDanmaku && (fullscreen || isVerticalVideo)) {
              CanvasDanmakuOverlay(
                engineState = danmakuEngine,
                showUser = isVerticalVideo && !fullscreen,
                areaFraction = appState.danmakuAreaFraction,
                textScale = if (fullscreen && isHorizontalVideo) {
                  appState.landscapeDanmakuFontScale * appState.danmakuFontScale
                } else {
                  appState.danmakuFontScale
                },
                opacity = appState.danmakuOpacity,
                modifier = Modifier
                  .fillMaxSize()
                  .padding(10.dp),
              )
            }

            androidx.compose.animation.AnimatedVisibility(
              visible = gestureHudText != null,
              enter = fadeIn(tween(100)),
              exit = fadeOut(tween(180)),
              modifier = Modifier.align(Alignment.Center),
            ) {
              Surface(
                shape = RoundedCornerShape(14.dp),
                color = Color.Black.copy(alpha = 0.76f),
                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.16f)),
              ) {
                Text(
                  text = gestureHudText.orEmpty(),
                  style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                  color = Color.White,
                  modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                )
              }
            }

            androidx.compose.animation.AnimatedVisibility(
              visible = mobileHudVisible || (!fullscreen && !verticalFullBleed),
              enter = fadeIn(tween(150)),
              exit = fadeOut(tween(180)),
              modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(end = 16.dp),
            ) {
              PlayerSideControlsOverlay(
                fullscreen = fullscreen,
                showFullscreen = isVideoAspectKnown && !isVerticalVideo,
                onToggleFullscreen = {
                  mobileHudTick += 1
                  if (fullscreen) {
                    fullscreen = false
                    fullscreenEntry = if (isLandscapeLayout) FullscreenEntry.ManualOff else FullscreenEntry.None
                  } else {
                    fullscreen = true
                    fullscreenEntry = FullscreenEntry.Manual
                  }
                },
                onOpenSettings = {
                  mobileHudTick += 1
                  showSettings = true
                },
                onReload = {
                  mobileHudTick += 1
                  manualReloadUrl()
                },
              )
            }
          }
        }

        if (!fullscreen && !verticalFullBleed && canShowDanmaku && isHorizontalVideo) {
          HubDanmakuPanel(
            entries = danmakuEngine.recentChatEntries,
            enhancedPortrait = isPortraitLayout,
            textScale = appState.danmakuFontScale,
            modifier = Modifier
              .fillMaxWidth()
              .weight(1f)
              .padding(top = 12.dp, bottom = 0.dp),
          )
        }
      }
    }

    PlayerBackground(fullscreen = fullscreen, content = content)

    if (showSettingsSheet) {
      ModalBottomSheet(onDismissRequest = { showSettings = false }) {
        settingsContent()
      }
    }
  }
}

private enum class FullscreenEntry {
  None,
  Auto,
  Manual,
  ManualOff,
}

@Composable
private fun TvStatusBadge(
  title: String,
) {
  Surface(
    shape = RoundedCornerShape(18.dp),
    color = Color(0xFF101724).copy(alpha = 0.92f),
    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.14f)),
  ) {
    Text(
      text = title,
      style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
      color = Color.White,
      modifier = Modifier.padding(horizontal = 24.dp, vertical = 14.dp),
    )
  }
}

@Composable
private fun TvStatusCard(
  title: String,
  subtitle: String,
  primaryLabel: String,
  onPrimary: () -> Unit,
  secondaryLabel: String? = null,
  onSecondary: (() -> Unit)? = null,
  focusRequester: FocusRequester,
  onCardFocusChanged: (Boolean) -> Unit = {},
) {
  Surface(
    shape = RoundedCornerShape(22.dp),
    color = Color(0xFF101724).copy(alpha = 0.95f),
    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.16f)),
    shadowElevation = 18.dp,
    modifier = Modifier
      .widthIn(max = 460.dp)
      .onFocusChanged { onCardFocusChanged(it.hasFocus) },
  ) {
    Column(
      modifier = Modifier.padding(horizontal = 28.dp, vertical = 22.dp),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Text(
        text = title,
        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Black),
        color = Color.White,
      )
      Text(
        text = subtitle,
        style = MaterialTheme.typography.bodyMedium,
        color = Color.White.copy(alpha = 0.72f),
        textAlign = TextAlign.Center,
        maxLines = 3,
        overflow = TextOverflow.Ellipsis,
      )
      Spacer(modifier = Modifier.height(4.dp))
      Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        CategoryPill(
          label = primaryLabel,
          selected = true,
          onClick = onPrimary,
          modifier = Modifier.focusRequester(focusRequester),
        )
        if (secondaryLabel != null && onSecondary != null) {
          CategoryPill(
            label = secondaryLabel,
            selected = false,
            onClick = onSecondary,
          )
        }
      }
    }
  }
}

@Composable
private fun CenteredLoadingIndicator(
  label: String = "加载中",
  modifier: Modifier = Modifier,
) {
  Surface(
    modifier = modifier,
    shape = RoundedCornerShape(18.dp),
    color = Color(0xFF101724).copy(alpha = 0.86f),
    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.14f)),
    tonalElevation = 0.dp,
    shadowElevation = 8.dp,
  ) {
    Row(
      modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      CircularProgressIndicator(
        strokeWidth = 3.dp,
        modifier = Modifier.size(22.dp),
        color = MaterialTheme.colorScheme.primary,
      )

      var dotCount by remember { mutableIntStateOf(0) }
      LaunchedEffect(Unit) {
        while (true) {
          delay(300L)
          dotCount = (dotCount + 1) % 4
        }
      }
      val dots = when (dotCount) {
        0 -> ""
        1 -> "."
        2 -> ".."
        else -> "..."
      }

      Text(
        text = "$label$dots",
        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
        color = Color.White.copy(alpha = 0.92f),
      )
    }
  }
}

@Composable
private fun PlayerBackground(
  fullscreen: Boolean,
  content: @Composable () -> Unit,
) {
  if (fullscreen) {
    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
      content()
    }
    return
  }

  val bg = MaterialTheme.colorScheme.background
  val accent = MaterialTheme.colorScheme.primary
  val isDark = bg.luminance() < 0.35f

  Box(
    modifier = Modifier
      .fillMaxSize()
      .drawWithCache {
        val w = size.width.coerceAtLeast(1f)
        val h = size.height.coerceAtLeast(1f)
        val linear = Brush.linearGradient(
          colors = listOf(
            bg,
            accent.copy(alpha = if (isDark) 0.05f else 0.10f),
            bg,
          ),
          start = Offset.Zero,
          end = Offset(w, h),
        )
        onDrawBehind {
          drawRect(brush = linear)
        }
      },
  ) {
    content()
  }
}

@Composable
private fun PlayerHeader(
  streamer: Streamer?,
  onBack: () -> Unit,
  followed: Boolean,
  onToggleFollow: (Streamer) -> Unit,
  modifier: Modifier = Modifier,
) {
  val liveDot = if (streamer?.isLive == true) MaterialTheme.colorScheme.primary else Color(0xFF9CA3AF)
  val glassBg = Brush.linearGradient(
    colors = listOf(
      Color.Black.copy(alpha = 0.42f),
      Color.Black.copy(alpha = 0.22f),
    ),
  )
  val glassBorder = Color.White.copy(alpha = 0.16f)

  Column(
    modifier = modifier
      .statusBarsPadding()
      .padding(vertical = 8.dp),
  ) {
    val closeSize = 40.dp
    val infoShape = RoundedCornerShape(closeSize / 2)
    val infoPrimary = Color.White.copy(alpha = 0.92f)
    val infoSecondary = Color.White.copy(alpha = 0.72f)
    val closeFg = Color.White.copy(alpha = 0.92f)

    BoxWithConstraints(modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
      val available = (maxWidth - closeSize - 10.dp).coerceAtLeast(0.dp)
      val infoWidth = (maxWidth * 0.66f)
        .coerceAtMost(available)
        .coerceAtLeast(200.dp.coerceAtMost(available))
      val avatarSize = closeSize - 8.dp

      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Surface(
          modifier = Modifier
            .width(infoWidth)
            .height(closeSize)
            .clip(infoShape),
          shape = infoShape,
          color = Color.Transparent,
          border = BorderStroke(1.dp, glassBorder),
          tonalElevation = 0.dp,
          shadowElevation = 0.dp,
        ) {
          Box(modifier = Modifier.background(glassBg)) {
            Row(
              modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 10.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              val avatar = normalizeHttpUrl(streamer?.avatarUrl)
              Box(modifier = Modifier.size(avatarSize)) {
                Box(
                  modifier = Modifier
                    .matchParentSize()
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.10f)),
                  contentAlignment = Alignment.Center,
                ) {
                  if (avatar != null) {
                    NetworkImage(url = avatar, contentDescription = streamer?.name, modifier = Modifier.matchParentSize())
                  } else {
                    Text(
                      text = streamer?.name?.take(1).orEmpty(),
                      color = infoPrimary,
                      style = MaterialTheme.typography.titleSmall,
                      textAlign = TextAlign.Center,
                    )
                  }
                }

                if (streamer != null) {
                  Box(
                    modifier = Modifier
                      .align(Alignment.BottomEnd)
                      .offset(x = 1.dp, y = 1.dp)
                      .size(10.dp)
                      .clip(CircleShape)
                      .background(liveDot)
                      .border(width = 2.dp, color = Color.Transparent, shape = CircleShape),
                  )
                }
              }

              Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(0.dp),
              ) {
                Text(
                  text = streamer?.name.orEmpty(),
                  style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Black),
                  color = infoPrimary,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                )
                Text(
                  text = streamer?.title?.trim().orEmpty(),
                  style = MaterialTheme.typography.labelSmall,
                  color = infoSecondary,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                )
              }

              if (streamer != null) {
                val iconTint = if (followed) Color(0xFFE11D48) else infoSecondary
                Box(
                  modifier = Modifier
                    .size(avatarSize)
                    .tvFocusRing(CircleShape)
                    .clip(CircleShape)
                    .clickable { onToggleFollow(streamer) },
                  contentAlignment = Alignment.Center,
                ) {
                  Icon(
                    imageVector = if (followed) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                    contentDescription = if (followed) "已收藏" else "收藏",
                    tint = iconTint,
                  )
                }
              }
            }
          }
        }

        Spacer(modifier = Modifier.weight(1f))

        Surface(
          modifier = Modifier
            .size(closeSize)
            .tvFocusRing(CircleShape)
            .clip(CircleShape)
            .clickable(onClick = onBack),
          shape = CircleShape,
          color = Color.Transparent,
          border = BorderStroke(1.dp, glassBorder),
          tonalElevation = 0.dp,
          shadowElevation = 0.dp,
        ) {
          Box(
            modifier = Modifier
              .fillMaxSize()
              .background(glassBg),
            contentAlignment = Alignment.Center,
          ) {
            Icon(
              imageVector = Icons.Default.Close,
              contentDescription = "关闭",
              tint = closeFg,
            )
          }
        }
      }
    }
  }
}

@Composable
private fun PlayerSideControlsOverlay(
  fullscreen: Boolean,
  showFullscreen: Boolean,
  onToggleFullscreen: () -> Unit,
  onOpenSettings: () -> Unit,
  onReload: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Column(
    modifier = modifier,
    verticalArrangement = Arrangement.spacedBy(14.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    ControlFab(icon = Icons.Default.Settings, onClick = onOpenSettings)
    ControlFab(icon = Icons.Default.Refresh, onClick = onReload)
    if (showFullscreen) {
      ControlFab(icon = Icons.Default.FullscreenExit.takeIf { fullscreen } ?: Icons.Default.Fullscreen, onClick = onToggleFullscreen)
    }
  }
}

@Composable
private fun ControlFab(
  icon: androidx.compose.ui.graphics.vector.ImageVector,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Surface(
    modifier = modifier
      .size(38.dp)
      .tvFocusRing(CircleShape)
      .clip(CircleShape)
      .clickable(onClick = onClick),
    shape = CircleShape,
    color = Color.White.copy(alpha = 0.10f),
    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.12f)),
    tonalElevation = 0.dp,
    shadowElevation = 0.dp,
  ) {
    Box(contentAlignment = Alignment.Center) {
      Icon(
        modifier = Modifier.size(25.dp),
        imageVector = icon,
        contentDescription = null,
        tint = Color.White.copy(alpha = 0.92f),
      )
    }
  }
}

@Composable
private fun HubDanmakuPanel(
  entries: List<IndexedDanmakuMessage>,
  enhancedPortrait: Boolean = false,
  textScale: Float = 1f,
  modifier: Modifier = Modifier,
) {
  val listState = rememberLazyListState()
  val itemSpacing = if (enhancedPortrait) 8.dp else 6.dp

  val display = entries.asReversed()
  val newestId = display.firstOrNull()?.id
  LaunchedEffect(newestId) {
    if (newestId != null) listState.scrollToItem(index = 0)
  }

  LazyColumn(
    modifier = modifier
      .fillMaxWidth()
      .fillMaxSize()
      .padding(horizontal = 10.dp, vertical = 6.dp),
    state = listState,
    reverseLayout = true,
    contentPadding = PaddingValues(0.dp),
    verticalArrangement = Arrangement.spacedBy(itemSpacing),
  ) {
    items(
      items = display,
      key = { it.id },
    ) { entry ->
      val msg = entry.message
      HubDanmakuRow(
        user = msg.user.trim().ifBlank { "匿名" },
        content = msg.content.trim(),
        enhancedPortrait = enhancedPortrait,
        textScale = textScale,
      )
    }
  }
}

@Composable
private fun HubDanmakuRow(
  user: String,
  content: String,
  enhancedPortrait: Boolean = false,
  textScale: Float = 1f,
  modifier: Modifier = Modifier,
) {
  val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
  val userChipBg = if (isDark) Color.White.copy(alpha = 0.10f) else MaterialTheme.colorScheme.surface
  val userChipBorder = if (isDark) null else BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.22f))
  val userFg = MaterialTheme.colorScheme.primary.copy(alpha = if (isDark) 0.72f else 0.90f)
  val contentFg = if (isDark) Color.White.copy(alpha = 0.84f) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.9f)

  Row(
    modifier = modifier.fillMaxWidth(),
    verticalAlignment = Alignment.Top,
    horizontalArrangement = Arrangement.spacedBy(if (enhancedPortrait) 8.dp else 6.dp),
  ) {
    Surface(
      shape = RoundedCornerShape(8.dp),
      color = userChipBg,
      border = userChipBorder,
      tonalElevation = 0.dp,
      shadowElevation = 0.dp,
    ) {
      Row(
        modifier = Modifier.padding(horizontal = if (enhancedPortrait) 8.dp else 6.dp, vertical = if (enhancedPortrait) 4.dp else 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        Text(
          text = user,
          style = scaleTextStyle(
            if (enhancedPortrait) MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold)
            else MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
            textScale,
          ),
          color = userFg,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }

    Text(
      text = content,
      style = scaleTextStyle(
        if (enhancedPortrait) MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold)
        else MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
        textScale,
      ),
      color = contentFg,
      modifier = Modifier
        .weight(1f)
        .padding(top = 0.dp),
      maxLines = if (enhancedPortrait) 4 else 3,
      overflow = TextOverflow.Ellipsis,
    )
  }
}

private fun scaleTextStyle(
  base: TextStyle,
  scale: Float,
): TextStyle {
  val s = scale.coerceIn(0.85f, 1.3f)
  if (s == 1f) return base
  return base.copy(
    fontSize = if (base.fontSize == TextUnit.Unspecified) base.fontSize else base.fontSize * s,
    lineHeight = if (base.lineHeight == TextUnit.Unspecified) base.lineHeight else base.lineHeight * s,
  )
}

@Composable
private fun RowWrap(
  items: List<Pair<String, String?>>,
  selected: String?,
  onSelect: (String?) -> Unit,
) {
  LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    items(items, key = { it.first }) { (label, value) ->
      val isSelected = value == selected || (value == null && selected == null)
      FilterChip(
        selected = isSelected,
        onClick = { onSelect(value) },
        label = { Text(label) },
      )
    }
  }
}

@Composable
private fun RowWrapInt(
  items: List<Pair<String, Int?>>,
  selected: Int?,
  onSelect: (Int?) -> Unit,
) {
  LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    items(items, key = { it.first }) { (label, value) ->
      val isSelected = value == selected || (value == null && selected == null)
      FilterChip(
        selected = isSelected,
        onClick = { onSelect(value) },
        label = { Text(label) },
      )
    }
  }
}

@Composable
private fun RowWrapFloat(
  items: List<Pair<String, Float>>,
  selected: Float,
  onSelect: (Float) -> Unit,
) {
  LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    items(items, key = { it.first }) { (label, value) ->
      val isSelected = kotlin.math.abs(value - selected) < 0.0001f
      FilterChip(
        selected = isSelected,
        onClick = { onSelect(value) },
        label = { Text(label) },
      )
    }
  }
}
