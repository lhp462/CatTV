package cattv.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.automirrored.filled.FormatListBulleted
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.ChatBubbleOutline
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Hd
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Router
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cattv.model.Platform
import cattv.model.Streamer
import cattv.ui.components.CategoryPill
import cattv.ui.components.NetworkImage
import cattv.ui.player.StreamPlaybackStats
import cattv.ui.player.VideoRenderMode
import cattv.ui.player.VideoScaleMode
import cattv.ui.player.VideoSharpenMode
import cattv.ui.system.formatCurrentClockHm
import cattv.util.formatViewerCountWanIfNeeded
import cattv.util.normalizeHttpUrl
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

enum class TvOsdMode {
  Hidden,
  ChannelDrawer,
  ControlsDock,
}

enum class TvOsdSection {
  None,
  Quality,
  Line,
  Enhance,
  Danmaku,
  Scale,
}

data class TvQualityOption(
  val label: String,
  val selected: Boolean,
  val onSelect: () -> Unit,
)

private fun platformBadgeColor(platform: Platform): Color = when (platform) {
  Platform.Douyu -> Color(0xFFFF6A00)
  Platform.Huya -> Color(0xFFF59E0B)
  Platform.Douyin -> Color(0xFFFE2C55)
  Platform.Bilibili -> Color(0xFFFB7299)
  Platform.Custom -> Color(0xFF38BDF8)
}

@Composable
fun TvPlayerOsd(
  osdMode: TvOsdMode,
  bannerOnlyVisible: Boolean,
  focusRequestSignal: Int,
  expandedSection: TvOsdSection,
  onExpandedSectionChange: (TvOsdSection) -> Unit,
  onOpenChannelDrawer: () -> Unit,
  onOpenControlsDock: () -> Unit,
  streamer: Streamer?,
  followed: Boolean,
  onToggleFollow: () -> Unit,
  playbackStats: StreamPlaybackStats,
  currentQualityLabel: String,
  qualityOptions: List<TvQualityOption>,
  currentLineLabel: String,
  lineOptions: List<TvQualityOption>,
  danmakuEnabled: Boolean,
  onToggleDanmaku: () -> Unit,
  danmakuFontScale: Float,
  onUpdateDanmakuFontScale: (Float) -> Unit,
  danmakuOpacity: Float,
  onUpdateDanmakuOpacity: (Float) -> Unit,
  danmakuAreaFraction: Float,
  onUpdateDanmakuAreaFraction: (Float) -> Unit,
  scaleMode: VideoScaleMode,
  onSelectScaleMode: (VideoScaleMode) -> Unit,
  sharpenMode: VideoSharpenMode,
  onSelectSharpenMode: (VideoSharpenMode) -> Unit,
  renderMode: VideoRenderMode = VideoRenderMode.Auto,
  onSelectRenderMode: (VideoRenderMode) -> Unit = {},
  preferHevc: Boolean,
  onTogglePreferHevc: () -> Unit,
  tunneledPlayback: Boolean = false,
  onToggleTunneledPlayback: () -> Unit = {},
  restoreDockSection: TvOsdSection = TvOsdSection.None,
  restoreDockSectionSignal: Int = 0,
  qualityLimitHint: String? = null,
  loginActionLabel: String? = null,
  onLoginAction: (() -> Unit)? = null,
  playlistTitle: String = "正在直播",
  playlist: List<Streamer>,
  onSelectChannel: (Streamer) -> Unit,
  onReload: () -> Unit,
  onExitPlayer: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val controlsVisible = osdMode == TvOsdMode.ControlsDock
  val drawerVisible = osdMode == TvOsdMode.ChannelDrawer
  val topBannerVisible = controlsVisible || bannerOnlyVisible

  val channelsBtnFocusRequester = remember { FocusRequester() }
  val qualityPillFocusRequester = remember { FocusRequester() }
  val linePillFocusRequester = remember { FocusRequester() }
  val enhancePillFocusRequester = remember { FocusRequester() }
  val danmakuPillFocusRequester = remember { FocusRequester() }
  val scalePillFocusRequester = remember { FocusRequester() }
  val reloadFocusRequester = remember { FocusRequester() }

  val activeChannelFocusRequester = remember { FocusRequester() }
  val fallbackChannelFocusRequester = remember { FocusRequester() }
  val drawerControlsFallbackRequester = remember { FocusRequester() }
  val selectedSubOptionFocusRequester = remember { FocusRequester() }

  var drawerHasFocus by remember { mutableStateOf(false) }
  var dockHasFocus by remember { mutableStateOf(false) }
  var subPanelHasFocus by remember { mutableStateOf(false) }
  var clockText by remember { mutableStateOf(formatCurrentClockHm()) }

  LaunchedEffect(topBannerVisible || drawerVisible) {
    if (!(topBannerVisible || drawerVisible)) return@LaunchedEffect
    while (true) {
      clockText = formatCurrentClockHm()
      delay(15_000L)
    }
  }

  val activeChannelIndex = remember(playlist, streamer?.roomId, streamer?.platform) {
    if (streamer == null) 0
    else playlist.indexOfFirst { it.platform == streamer.platform && it.roomId == streamer.roomId }.coerceAtLeast(0)
  }
  val channelListState = rememberLazyListState()

  // Deterministic frame-synchronized focus routing for Channel Drawer (verifies actual focus landed!).
  LaunchedEffect(drawerVisible, focusRequestSignal, playlist.size, activeChannelIndex) {
    if (!drawerVisible) {
      drawerHasFocus = false
      return@LaunchedEffect
    }
    if (playlist.isNotEmpty()) {
      runCatching {
        channelListState.scrollToItem((activeChannelIndex - 2).coerceAtLeast(0))
      }
    }
    repeat(14) { attempt ->
      withFrameNanos { }
      if (drawerHasFocus) return@LaunchedEffect
      if (playlist.isNotEmpty()) {
        runCatching { activeChannelFocusRequester.requestFocus() }
        withFrameNanos { }
        if (drawerHasFocus) return@LaunchedEffect
        runCatching { fallbackChannelFocusRequester.requestFocus() }
      } else {
        runCatching { drawerControlsFallbackRequester.requestFocus() }
      }
      withFrameNanos { }
      if (drawerHasFocus) return@LaunchedEffect
      delay(if (attempt < 5) 20L else 35L)
    }
  }

  // Deterministic frame-synchronized focus routing for Bottom Controls Dock.
  LaunchedEffect(controlsVisible, focusRequestSignal) {
    if (!controlsVisible) {
      dockHasFocus = false
      return@LaunchedEffect
    }
    repeat(12) { attempt ->
      withFrameNanos { }
      if (dockHasFocus || subPanelHasFocus) return@LaunchedEffect
      val primaryTarget = if (playlist.isNotEmpty()) channelsBtnFocusRequester else reloadFocusRequester
      runCatching { primaryTarget.requestFocus() }
      withFrameNanos { }
      if (dockHasFocus || subPanelHasFocus) return@LaunchedEffect
      runCatching { reloadFocusRequester.requestFocus() }
      withFrameNanos { }
      if (dockHasFocus || subPanelHasFocus) return@LaunchedEffect
      delay(if (attempt < 5) 20L else 35L)
    }
  }

  // Restore focus directly to the parent dock button when pressing Back inside an expanded sub-panel.
  LaunchedEffect(controlsVisible, restoreDockSectionSignal) {
    if (!controlsVisible || restoreDockSectionSignal <= 0 || restoreDockSection == TvOsdSection.None) return@LaunchedEffect
    val target = when (restoreDockSection) {
      TvOsdSection.Quality -> qualityPillFocusRequester
      TvOsdSection.Line -> linePillFocusRequester
      TvOsdSection.Enhance -> enhancePillFocusRequester
      TvOsdSection.Danmaku -> danmakuPillFocusRequester
      TvOsdSection.Scale -> scalePillFocusRequester
      TvOsdSection.None -> null
    } ?: return@LaunchedEffect
    repeat(8) { attempt ->
      withFrameNanos { }
      if (dockHasFocus) return@LaunchedEffect
      runCatching { target.requestFocus() }
      withFrameNanos { }
      if (dockHasFocus) return@LaunchedEffect
      delay(if (attempt < 4) 18L else 30L)
    }
  }

  // Deterministic focus routing into expanded sub-panel (Quality / Line / Enhance / Danmaku / Scale).
  LaunchedEffect(controlsVisible, expandedSection) {
    if (!controlsVisible || expandedSection == TvOsdSection.None) {
      subPanelHasFocus = false
      return@LaunchedEffect
    }
    repeat(12) { attempt ->
      withFrameNanos { }
      if (subPanelHasFocus) return@LaunchedEffect
      runCatching { selectedSubOptionFocusRequester.requestFocus() }
      withFrameNanos { }
      if (subPanelHasFocus) return@LaunchedEffect
      delay(if (attempt < 5) 20L else 35L)
    }
  }

  fun closeSubSectionAndRestoreFocus(section: TvOsdSection) {
    onExpandedSectionChange(TvOsdSection.None)
    val requester = when (section) {
      TvOsdSection.Quality -> qualityPillFocusRequester
      TvOsdSection.Line -> linePillFocusRequester
      TvOsdSection.Enhance -> enhancePillFocusRequester
      TvOsdSection.Danmaku -> danmakuPillFocusRequester
      TvOsdSection.Scale -> scalePillFocusRequester
      TvOsdSection.None -> null
    }
    requester?.let { runCatching { it.requestFocus() } }
  }

  Box(modifier = modifier.fillMaxSize()) {
    // ==================== 1. Sleek Top Info Banner ====================
    AnimatedVisibility(
      visible = topBannerVisible,
      enter = fadeIn(tween(180)) + slideInVertically(tween(200)) { -it / 2 },
      exit = fadeOut(tween(150)) + slideOutVertically(tween(170)) { -it / 2 },
      modifier = Modifier.align(Alignment.TopCenter),
    ) {
      Box(
        modifier = Modifier
          .fillMaxWidth()
          .background(
            Brush.verticalGradient(
              colors = listOf(
                Color(0xD9070B12),
                Color(0x66070B12),
                Color.Transparent,
              ),
            ),
          )
          .padding(horizontal = 32.dp, vertical = 22.dp),
      ) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            modifier = Modifier.weight(1f),
          ) {
            val avatar = normalizeHttpUrl(streamer?.avatarUrl)
            val badgeColor = streamer?.platform?.let(::platformBadgeColor) ?: MaterialTheme.colorScheme.primary
            Box(
              modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .background(badgeColor.copy(alpha = 0.22f))
                .padding(2.dp)
                .clip(CircleShape)
                .background(Color(0xFF131B2B)),
              contentAlignment = Alignment.Center,
            ) {
              if (avatar != null) {
                NetworkImage(url = avatar, contentDescription = streamer?.name, modifier = Modifier.fillMaxSize())
              } else {
                Text(
                  text = streamer?.name?.take(1).orEmpty(),
                  style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Black),
                  color = Color.White,
                )
              }
            }

            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
              Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
              ) {
                if (streamer != null) {
                  Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = badgeColor,
                  ) {
                    Text(
                      text = streamer.platform.title,
                      style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Black),
                      color = Color.White,
                      modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                    )
                  }
                }
                Text(
                  text = streamer?.name.orEmpty(),
                  style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Black),
                  color = Color.White,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                )
                val viewer = streamer?.viewerText?.takeIf { it.isNotBlank() }?.let(::formatViewerCountWanIfNeeded)
                if (viewer != null) {
                  Text(
                    text = "· $viewer",
                    style = MaterialTheme.typography.labelMedium,
                    color = Color.White.copy(alpha = 0.72f),
                  )
                }
              }

              Text(
                text = streamer?.title?.trim().orEmpty(),
                style = MaterialTheme.typography.bodyMedium,
                color = Color.White.copy(alpha = 0.80f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
            }
          }

          Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            if (!qualityLimitHint.isNullOrBlank()) {
              TvTelemetryChip(
                text = qualityLimitHint,
                containerColor = Color(0xD8452408),
                borderColor = Color(0xFFF59E0B).copy(alpha = 0.65f),
                textColor = Color(0xFFFDE68A),
              )
            }
            if (sharpenMode != VideoSharpenMode.Off) {
              TvTelemetryChip(
                text = "增强·${sharpenMode.label}",
                containerColor = Color(0xCC0A2E2A),
                borderColor = Color(0xFF2DD4BF).copy(alpha = 0.50f),
                textColor = Color(0xFF5EEAD4),
              )
            }
            if (playbackStats.colorSafeActive) {
              TvTelemetryChip(
                text = "色彩防过曝",
                containerColor = Color(0xCC1E2914),
                borderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.50f),
                textColor = MaterialTheme.colorScheme.primary,
              )
            }
            if (playbackStats.tunneled) {
              TvTelemetryChip(
                text = "硬件隧道",
                containerColor = Color(0xCC10253F),
                borderColor = Color(0xFF38BDF8).copy(alpha = 0.55f),
                textColor = Color(0xFF7DD3FC),
              )
            }
            if (playbackStats.summaryLabel.isNotBlank()) {
              TvTelemetryChip(
                text = playbackStats.summaryLabel,
                containerColor = Color(0xAA0C1320),
                borderColor = Color.White.copy(alpha = 0.16f),
                textColor = MaterialTheme.colorScheme.primary,
              )
            }
            TvTelemetryChip(
              text = clockText,
              containerColor = Color(0xAA0C1320),
              borderColor = Color.White.copy(alpha = 0.14f),
              textColor = Color.White.copy(alpha = 0.94f),
            )
          }
        }
      }
    }

    // ==================== 2. Floating Left Glass Channel Drawer (下键直达选台) ====================
    AnimatedVisibility(
      visible = drawerVisible,
      enter = fadeIn(tween(170)) + slideInHorizontally(tween(210)) { -it / 3 },
      exit = fadeOut(tween(140)) + slideOutHorizontally(tween(170)) { -it / 3 },
      modifier = Modifier
        .align(Alignment.CenterStart)
        .fillMaxHeight()
        .padding(start = 24.dp, top = 22.dp, bottom = 22.dp),
    ) {
      Surface(
        modifier = Modifier
          .width(388.dp)
          .fillMaxHeight()
          .onFocusChanged { drawerHasFocus = it.hasFocus },
        shape = RoundedCornerShape(24.dp),
        color = Color(0xEB0B1220),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.13f)),
        shadowElevation = 24.dp,
        tonalElevation = 0.dp,
      ) {
        Column(
          modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 18.dp),
          verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
          // Drawer Header
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(9.dp),
            ) {
              Box(
                modifier = Modifier
                  .size(9.dp)
                  .clip(CircleShape)
                  .background(Color(0xFF22C55E)),
              )
              Text(
                text = playlistTitle,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Black),
                color = Color.White,
              )
              Surface(
                shape = RoundedCornerShape(999.dp),
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.18f),
              ) {
                Text(
                  text = "${playlist.size}",
                  style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.ExtraBold),
                  color = MaterialTheme.colorScheme.primary,
                  modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                )
              }
            }
            Text(
              text = clockText,
              style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
              color = Color.White.copy(alpha = 0.60f),
            )
          }

          // Subtle separator
          Box(
            modifier = Modifier
              .fillMaxWidth()
              .height(1.dp)
              .background(Color.White.copy(alpha = 0.08f)),
          )

          if (playlist.isEmpty()) {
            Box(
              modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
              contentAlignment = Alignment.Center,
            ) {
              Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
              ) {
                Text(
                  text = "暂无其他开播频道",
                  style = MaterialTheme.typography.bodyMedium,
                  color = Color.White.copy(alpha = 0.65f),
                )
                TvDockActionButton(
                  icon = Icons.Default.AutoAwesome,
                  label = "打开播控设置",
                  selected = true,
                  onClick = onOpenControlsDock,
                  modifier = Modifier.focusRequester(drawerControlsFallbackRequester),
                )
              }
            }
          } else {
            LazyColumn(
              state = channelListState,
              modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
              contentPadding = PaddingValues(vertical = 4.dp),
              verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              itemsIndexed(
                playlist,
                key = { _, s -> "${s.platform.name}:${s.roomId}" },
              ) { index, candidate ->
                val isPlaying = streamer != null &&
                  candidate.platform == streamer.platform &&
                  candidate.roomId == streamer.roomId
                val itemModifier = when {
                  index == activeChannelIndex -> Modifier.focusRequester(activeChannelFocusRequester)
                  index == channelListState.firstVisibleItemIndex -> Modifier.focusRequester(fallbackChannelFocusRequester)
                  else -> Modifier
                }
                TvChannelDrawerRow(
                  streamer = candidate,
                  isPlaying = isPlaying,
                  onClick = {
                    if (!isPlaying) {
                      onSelectChannel(candidate)
                    } else {
                      onOpenControlsDock()
                    }
                  },
                  modifier = itemModifier,
                )
              }
            }
          }

          // Drawer Footer Key Legend
          Box(
            modifier = Modifier
              .fillMaxWidth()
              .height(1.dp)
              .background(Color.White.copy(alpha = 0.07f)),
          )
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text(
              text = "↑↓ 选台 · 确定切换",
              style = MaterialTheme.typography.labelSmall,
              color = Color.White.copy(alpha = 0.56f),
            )
            Text(
              text = "→ 播控设置 · 返回关闭",
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.primary.copy(alpha = 0.85f),
            )
          }
        }
      }
    }

    // ==================== 3. Sleek Bottom Floating Cinema Control Dock (确认/菜单/上键呼出) ====================
    AnimatedVisibility(
      visible = controlsVisible,
      enter = fadeIn(tween(170)) + slideInVertically(tween(210)) { it / 2 },
      exit = fadeOut(tween(140)) + slideOutVertically(tween(170)) { it / 2 },
      modifier = Modifier
        .align(Alignment.BottomCenter)
        .fillMaxWidth(),
    ) {
      Column(
        modifier = Modifier
          .fillMaxWidth()
          .background(
            Brush.verticalGradient(
              colors = listOf(
                Color.Transparent,
                Color(0x99060A12),
                Color(0xE0060A12),
              ),
            ),
          )
          .padding(start = 28.dp, end = 28.dp, top = 26.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        // Expandable Frosted Sub-Panel (Quality / Line / Enhance / Danmaku / Scale)
        if (expandedSection != TvOsdSection.None) {
          Surface(
            shape = RoundedCornerShape(20.dp),
            color = Color(0xF0101829),
            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.14f)),
            shadowElevation = 18.dp,
            modifier = Modifier
              .fillMaxWidth()
              .onFocusChanged { subPanelHasFocus = it.hasFocus },
          ) {
            Column(
              modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
              verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
              when (expandedSection) {
                TvOsdSection.Quality -> {
                  val targetIdx = qualityOptions.indexOfFirst { it.selected }.coerceAtLeast(0)
                  Text("选择清晰度", style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold), color = Color.White.copy(alpha = 0.78f))
                  LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    itemsIndexed(qualityOptions, key = { idx, it -> "${it.label}_$idx" }) { idx, opt ->
                      CategoryPill(
                        label = opt.label,
                        selected = opt.selected,
                        onClick = {
                          opt.onSelect()
                          closeSubSectionAndRestoreFocus(TvOsdSection.Quality)
                        },
                        modifier = if (idx == targetIdx) Modifier.focusRequester(selectedSubOptionFocusRequester) else Modifier,
                      )
                    }
                  }
                }

                TvOsdSection.Line -> {
                  val targetIdx = lineOptions.indexOfFirst { it.selected }.coerceAtLeast(0)
                  Text("选择 CDN 播放线路", style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold), color = Color.White.copy(alpha = 0.78f))
                  LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    itemsIndexed(lineOptions, key = { idx, it -> "${it.label}_$idx" }) { idx, opt ->
                      CategoryPill(
                        label = opt.label,
                        selected = opt.selected,
                        onClick = {
                          opt.onSelect()
                          closeSubSectionAndRestoreFocus(TvOsdSection.Line)
                        },
                        modifier = if (idx == targetIdx) Modifier.focusRequester(selectedSubOptionFocusRequester) else Modifier,
                      )
                    }
                  }
                }

                TvOsdSection.Enhance -> {
                  val modes = VideoSharpenMode.entries
                  val targetIdx = modes.indexOf(sharpenMode).coerceAtLeast(0)
                  Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                  ) {
                    Text(
                      "画质增强",
                      style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                      color = Color.White.copy(alpha = 0.78f),
                      modifier = Modifier.width(86.dp),
                    )
                    modes.forEachIndexed { idx, mode ->
                      CategoryPill(
                        label = mode.label,
                        selected = mode == sharpenMode,
                        onClick = { onSelectSharpenMode(mode) },
                        modifier = if (idx == targetIdx) Modifier.focusRequester(selectedSubOptionFocusRequester) else Modifier,
                      )
                    }
                    Text(
                      text = if (sharpenMode == VideoSharpenMode.Off) "零拷贝 60fps 优先" else "单Pass 60fps 保障",
                      style = MaterialTheme.typography.labelSmall,
                      color = Color.White.copy(alpha = 0.50f),
                    )
                  }
                  Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                  ) {
                    Text(
                      "高清编码",
                      style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                      color = Color.White.copy(alpha = 0.78f),
                      modifier = Modifier.width(86.dp),
                    )
                    CategoryPill(
                      label = "HEVC / AV1 优先",
                      selected = preferHevc,
                      onClick = { if (!preferHevc) onTogglePreferHevc() },
                    )
                    CategoryPill(
                      label = "AVC (H.264) 兼容",
                      selected = !preferHevc,
                      onClick = { if (preferHevc) onTogglePreferHevc() },
                    )
                  }
                  Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                  ) {
                    Text(
                      "色彩渲染",
                      style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                      color = Color.White.copy(alpha = 0.78f),
                      modifier = Modifier.width(86.dp),
                    )
                    VideoRenderMode.entries.forEach { mode ->
                      CategoryPill(
                        label = mode.label,
                        selected = renderMode == mode,
                        onClick = { onSelectRenderMode(mode) },
                      )
                    }
                    Text(
                      text = if (playbackStats.colorSafeActive) "当前: GPU sRGB 防过曝" else "当前: SurfaceView 直出",
                      style = MaterialTheme.typography.labelSmall,
                      color = Color.White.copy(alpha = 0.50f),
                    )
                  }
                  Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                  ) {
                    Text(
                      "播放管线",
                      style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                      color = Color.White.copy(alpha = 0.78f),
                      modifier = Modifier.width(86.dp),
                    )
                    CategoryPill(
                      label = "标准零拷贝 (推荐)",
                      selected = !tunneledPlayback,
                      onClick = { if (tunneledPlayback) onToggleTunneledPlayback() },
                    )
                    CategoryPill(
                      label = "硬件隧道 (低抖动)",
                      selected = tunneledPlayback,
                      onClick = { if (!tunneledPlayback) onToggleTunneledPlayback() },
                    )
                    if (tunneledPlayback && (sharpenMode != VideoSharpenMode.Off || playbackStats.colorSafeActive)) {
                      Text(
                        text = if (playbackStats.colorSafeActive) "色彩防过曝模式下自动停用硬件隧道" else "开启画质增强时自动回退标准模式",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFFFDE68A).copy(alpha = 0.85f),
                      )
                    }
                  }
                }

                TvOsdSection.Scale -> {
                  val modes = VideoScaleMode.entries
                  val targetIdx = modes.indexOf(scaleMode).coerceAtLeast(0)
                  Text("画面比例", style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold), color = Color.White.copy(alpha = 0.78f))
                  LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    itemsIndexed(modes, key = { _, m -> m.name }) { idx, mode ->
                      CategoryPill(
                        label = mode.label,
                        selected = mode == scaleMode,
                        onClick = {
                          onSelectScaleMode(mode)
                          closeSubSectionAndRestoreFocus(TvOsdSection.Scale)
                        },
                        modifier = if (idx == targetIdx) Modifier.focusRequester(selectedSubOptionFocusRequester) else Modifier,
                      )
                    }
                  }
                }

                TvOsdSection.Danmaku -> {
                  Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                  ) {
                    Text("开关", style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold), color = Color.White.copy(alpha = 0.72f), modifier = Modifier.width(46.dp))
                    CategoryPill(
                      label = "开启弹幕",
                      selected = danmakuEnabled,
                      onClick = { if (!danmakuEnabled) onToggleDanmaku() },
                      modifier = Modifier.focusRequester(selectedSubOptionFocusRequester),
                    )
                    CategoryPill(
                      label = "关闭弹幕",
                      selected = !danmakuEnabled,
                      onClick = { if (danmakuEnabled) onToggleDanmaku() },
                    )
                  }
                  if (danmakuEnabled) {
                    Row(
                      verticalAlignment = Alignment.CenterVertically,
                      horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                      Text("字号", style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold), color = Color.White.copy(alpha = 0.72f), modifier = Modifier.width(46.dp))
                      val sizes = listOf("小" to 1.0f, "标准" to 1.2f, "大" to 1.45f, "特大" to 1.75f)
                      sizes.forEach { (label, v) ->
                        val sel = kotlin.math.abs(danmakuFontScale - v) < 0.08f
                        CategoryPill(
                          label = label,
                          selected = sel,
                          onClick = { onUpdateDanmakuFontScale(v) },
                        )
                      }
                    }
                    Row(
                      verticalAlignment = Alignment.CenterVertically,
                      horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                      Text("透明", style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold), color = Color.White.copy(alpha = 0.72f), modifier = Modifier.width(46.dp))
                      val opacities = listOf("100%" to 1.0f, "85%" to 0.85f, "70%" to 0.70f, "50%" to 0.50f)
                      opacities.forEach { (label, v) ->
                        val sel = kotlin.math.abs(danmakuOpacity - v) < 0.06f
                        CategoryPill(
                          label = label,
                          selected = sel,
                          onClick = { onUpdateDanmakuOpacity(v) },
                        )
                      }
                    }
                    Row(
                      verticalAlignment = Alignment.CenterVertically,
                      horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                      Text("区域", style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold), color = Color.White.copy(alpha = 0.72f), modifier = Modifier.width(46.dp))
                      val areas = listOf("上1/4" to 0.25f, "半屏" to 0.5f, "3/4屏" to 0.75f, "全屏" to 1.0f)
                      areas.forEach { (label, v) ->
                        val sel = kotlin.math.abs(danmakuAreaFraction - v) < 0.06f
                        CategoryPill(
                          label = label,
                          selected = sel,
                          onClick = { onUpdateDanmakuAreaFraction(v) },
                        )
                      }
                    }
                  }
                }

                TvOsdSection.None -> Unit
              }
            }
          }
        }

        // Floating Glass Action Dock Bar
        Surface(
          shape = RoundedCornerShape(22.dp),
          color = Color(0xE80D1524),
          border = BorderStroke(1.dp, Color.White.copy(alpha = 0.13f)),
          shadowElevation = 20.dp,
          modifier = Modifier
            .fillMaxWidth()
            .onFocusChanged { dockHasFocus = it.hasFocus },
        ) {
          LazyRow(
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth(),
          ) {
            if (playlist.isNotEmpty()) {
              item(key = "dock_channels") {
                TvDockActionButton(
                  icon = Icons.AutoMirrored.Filled.FormatListBulleted,
                  label = "选台 (${playlist.size})",
                  selected = false,
                  onClick = onOpenChannelDrawer,
                  modifier = Modifier.focusRequester(channelsBtnFocusRequester),
                )
              }
            }

            if (qualityOptions.size > 1) {
              item(key = "dock_quality") {
                TvDockActionButton(
                  icon = Icons.Default.Hd,
                  label = "画质·$currentQualityLabel",
                  selected = expandedSection == TvOsdSection.Quality,
                  onClick = {
                    onExpandedSectionChange(
                      if (expandedSection == TvOsdSection.Quality) TvOsdSection.None else TvOsdSection.Quality,
                    )
                  },
                  modifier = Modifier.focusRequester(qualityPillFocusRequester),
                )
              }
            }

            if (lineOptions.size > 1) {
              item(key = "dock_line") {
                TvDockActionButton(
                  icon = Icons.Default.Router,
                  label = "线路·$currentLineLabel",
                  selected = expandedSection == TvOsdSection.Line,
                  onClick = {
                    onExpandedSectionChange(
                      if (expandedSection == TvOsdSection.Line) TvOsdSection.None else TvOsdSection.Line,
                    )
                  },
                  modifier = Modifier.focusRequester(linePillFocusRequester),
                )
              }
            }

            item(key = "dock_enhance") {
              TvDockActionButton(
                icon = Icons.Default.AutoAwesome,
                label = if (sharpenMode == VideoSharpenMode.Off) "画质·原画" else "增强·${sharpenMode.label}",
                selected = expandedSection == TvOsdSection.Enhance || sharpenMode != VideoSharpenMode.Off || tunneledPlayback,
                onClick = {
                  onExpandedSectionChange(
                    if (expandedSection == TvOsdSection.Enhance) TvOsdSection.None else TvOsdSection.Enhance,
                  )
                },
                modifier = Modifier.focusRequester(enhancePillFocusRequester),
              )
            }

            if (!loginActionLabel.isNullOrBlank() && onLoginAction != null) {
              item(key = "dock_login_unlock") {
                TvDockActionButton(
                  icon = Icons.Default.QrCode2,
                  label = loginActionLabel,
                  selected = true,
                  accentHighlight = true,
                  onClick = onLoginAction,
                )
              }
            }

            item(key = "dock_danmaku") {
              TvDockActionButton(
                icon = Icons.Default.ChatBubbleOutline,
                label = if (danmakuEnabled) "弹幕·开" else "弹幕·关",
                selected = expandedSection == TvOsdSection.Danmaku || danmakuEnabled,
                onClick = {
                  onExpandedSectionChange(
                    if (expandedSection == TvOsdSection.Danmaku) TvOsdSection.None else TvOsdSection.Danmaku,
                  )
                },
                modifier = Modifier.focusRequester(danmakuPillFocusRequester),
              )
            }

            item(key = "dock_scale") {
              TvDockActionButton(
                icon = Icons.Default.AspectRatio,
                label = scaleMode.label,
                selected = expandedSection == TvOsdSection.Scale,
                onClick = {
                  onExpandedSectionChange(
                    if (expandedSection == TvOsdSection.Scale) TvOsdSection.None else TvOsdSection.Scale,
                  )
                },
                modifier = Modifier.focusRequester(scalePillFocusRequester),
              )
            }

            item(key = "dock_reload") {
              TvDockActionButton(
                icon = Icons.Default.Refresh,
                label = "刷新",
                selected = false,
                onClick = onReload,
                modifier = Modifier.focusRequester(reloadFocusRequester),
              )
            }

            if (streamer != null) {
              item(key = "dock_follow") {
                TvDockActionButton(
                  icon = if (followed) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                  label = if (followed) "已关注" else "关注",
                  selected = followed,
                  onClick = onToggleFollow,
                )
              }
            }

            item(key = "dock_exit") {
              TvDockActionButton(
                icon = Icons.AutoMirrored.Filled.ExitToApp,
                label = "退出",
                selected = false,
                onClick = onExitPlayer,
              )
            }
          }
        }

        // Quiet remote shortcut legend
        Text(
          text = "下键 打开选台列表   ·   频道± 快速换台   ·   菜单/确认 播控   ·   返回 收起",
          style = MaterialTheme.typography.labelSmall,
          color = Color.White.copy(alpha = 0.52f),
        )
      }
    }
  }
}

@Composable
private fun TvTelemetryChip(
  text: String,
  containerColor: Color,
  borderColor: Color,
  textColor: Color,
) {
  Surface(
    shape = RoundedCornerShape(999.dp),
    color = containerColor,
    border = BorderStroke(1.dp, borderColor),
  ) {
    Text(
      text = text,
      style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
      color = textColor,
      modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
    )
  }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TvDockActionButton(
  icon: ImageVector,
  label: String,
  selected: Boolean,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  accentHighlight: Boolean = false,
) {
  var isFocused by remember { mutableStateOf(false) }
  val bringIntoViewRequester = remember { BringIntoViewRequester() }
  val scope = rememberCoroutineScope()
  val scale by animateFloatAsState(
    targetValue = if (isFocused) 1.06f else 1.0f,
    animationSpec = spring(
      dampingRatio = Spring.DampingRatioNoBouncy,
      stiffness = Spring.StiffnessMedium,
    ),
    label = "dockBtnScale",
  )

  val shape = RoundedCornerShape(14.dp)
  val bgColor = when {
    isFocused -> Color(0xFFF7F8FA)
    accentHighlight -> Color(0xFF452408).copy(alpha = 0.92f)
    selected -> MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
    else -> Color.White.copy(alpha = 0.07f)
  }
  val contentColor = when {
    isFocused -> Color(0xFF0B0E14)
    accentHighlight -> Color(0xFFFDE68A)
    selected -> MaterialTheme.colorScheme.primary
    else -> Color.White.copy(alpha = 0.88f)
  }
  val border = when {
    isFocused -> BorderStroke(1.dp, Color.Transparent)
    accentHighlight -> BorderStroke(1.dp, Color(0xFFF59E0B).copy(alpha = 0.72f))
    selected -> BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f))
    else -> BorderStroke(1.dp, Color.White.copy(alpha = 0.09f))
  }

  Surface(
    modifier = modifier
      .graphicsLayer {
        scaleX = scale
        scaleY = scale
      }
      .bringIntoViewRequester(bringIntoViewRequester)
      .onFocusChanged { state ->
        isFocused = state.isFocused
        if (state.isFocused) {
          scope.launch { runCatching { bringIntoViewRequester.bringIntoView() } }
        }
      }
      .clip(shape)
      .clickable(onClick = onClick),
    shape = shape,
    color = bgColor,
    border = border,
    tonalElevation = 0.dp,
    shadowElevation = 0.dp,
  ) {
    Row(
      modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
      Icon(
        imageVector = icon,
        contentDescription = label,
        tint = contentColor,
        modifier = Modifier.size(18.dp),
      )
      Text(
        text = label,
        style = MaterialTheme.typography.bodyMedium.copy(
          fontWeight = if (isFocused || selected) FontWeight.ExtraBold else FontWeight.SemiBold,
        ),
        color = contentColor,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TvChannelDrawerRow(
  streamer: Streamer,
  isPlaying: Boolean,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  var isFocused by remember { mutableStateOf(false) }
  val bringIntoViewRequester = remember { BringIntoViewRequester() }
  val scope = rememberCoroutineScope()
  val scale by animateFloatAsState(
    targetValue = if (isFocused) 1.025f else 1.0f,
    animationSpec = spring(
      dampingRatio = Spring.DampingRatioNoBouncy,
      stiffness = Spring.StiffnessMedium,
    ),
    label = "drawerRowScale",
  )

  val shape = RoundedCornerShape(15.dp)
  val cover = normalizeHttpUrl(streamer.coverUrl) ?: normalizeHttpUrl(streamer.avatarUrl)
  val badgeColor = platformBadgeColor(streamer.platform)

  val bgColor = when {
    isFocused -> Color(0xFF232B3A)
    isPlaying -> MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
    else -> Color.White.copy(alpha = 0.04f)
  }
  val border = when {
    isFocused -> BorderStroke(2.dp, Color(0xFFF7F8FA))
    isPlaying -> BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f))
    else -> BorderStroke(1.dp, Color.White.copy(alpha = 0.06f))
  }

  Surface(
    modifier = modifier
      .fillMaxWidth()
      .graphicsLayer {
        scaleX = scale
        scaleY = scale
      }
      .bringIntoViewRequester(bringIntoViewRequester)
      .onFocusChanged { state ->
        isFocused = state.isFocused
        if (state.isFocused) {
          scope.launch { runCatching { bringIntoViewRequester.bringIntoView() } }
        }
      }
      .clip(shape)
      .clickable(onClick = onClick),
    shape = shape,
    color = bgColor,
    border = border,
    tonalElevation = 0.dp,
    shadowElevation = 0.dp,
  ) {
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 10.dp, vertical = 9.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      // Compact 16:9 Live Preview Thumbnail
      Box(
        modifier = Modifier
          .width(96.dp)
          .aspectRatio(16f / 9f)
          .clip(RoundedCornerShape(10.dp))
          .background(Color(0xFF172233)),
        contentAlignment = Alignment.Center,
      ) {
        if (cover != null) {
          NetworkImage(
            url = cover,
            contentDescription = streamer.title,
            modifier = Modifier.fillMaxSize(),
          )
        } else {
          Text(
            text = streamer.name.take(1),
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Black),
            color = Color.White.copy(alpha = 0.72f),
          )
        }

        // Subtle bottom scrim for legibility
        Box(
          modifier = Modifier
            .matchParentSize()
            .background(
              Brush.verticalGradient(
                0.45f to Color.Transparent,
                1.0f to Color.Black.copy(alpha = 0.65f),
              ),
            ),
        )

        // Platform mini tag on top-left
        Surface(
          shape = RoundedCornerShape(4.dp),
          color = badgeColor.copy(alpha = 0.92f),
          modifier = Modifier
            .align(Alignment.TopStart)
            .padding(4.dp),
        ) {
          Text(
            text = streamer.platform.title,
            fontSize = 9.sp,
            fontWeight = FontWeight.Black,
            color = Color.White,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
          )
        }

        if (isPlaying) {
          Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier
              .align(Alignment.BottomEnd)
              .padding(4.dp)
              .size(20.dp),
          ) {
            Box(contentAlignment = Alignment.Center) {
              Icon(
                imageVector = Icons.Default.PlayArrow,
                contentDescription = "播放中",
                tint = Color(0xFF071019),
                modifier = Modifier.size(14.dp),
              )
            }
          }
        }
      }

      // Streamer Name, Title & Status
      Column(
        modifier = Modifier.weight(1f),
        verticalArrangement = Arrangement.spacedBy(3.dp),
      ) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Text(
            text = streamer.name,
            style = MaterialTheme.typography.bodyMedium.copy(
              fontWeight = if (isFocused || isPlaying) FontWeight.Black else FontWeight.Bold,
            ),
            color = if (isFocused) Color.White else Color.White.copy(alpha = 0.93f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
          )
          Spacer(modifier = Modifier.width(6.dp))
          if (isPlaying) {
            Text(
              text = "播放中",
              fontSize = 10.sp,
              fontWeight = FontWeight.Black,
              color = MaterialTheme.colorScheme.primary,
            )
          } else {
            val viewer = streamer.viewerText.takeIf { it.isNotBlank() }?.let(::formatViewerCountWanIfNeeded)
            if (viewer != null) {
              Text(
                text = viewer,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color.White.copy(alpha = 0.56f),
                maxLines = 1,
              )
            }
          }
        }

        Text(
          text = streamer.title.trim().ifBlank { "直播中" },
          style = MaterialTheme.typography.labelMedium,
          color = if (isFocused) Color.White.copy(alpha = 0.88f) else Color.White.copy(alpha = 0.62f),
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }
  }
}
