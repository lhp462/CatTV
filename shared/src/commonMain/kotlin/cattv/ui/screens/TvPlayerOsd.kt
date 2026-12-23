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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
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
import androidx.compose.material.icons.filled.MoreHoriz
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
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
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
import cattv.theme.platformBrandColor
import cattv.ui.components.CategoryPill
import cattv.ui.components.NetworkImage
import cattv.ui.components.requestFocusWithRetry
import cattv.ui.player.StreamPlaybackStats
import cattv.ui.player.VideoRenderMode
import cattv.ui.player.VideoScaleMode
import cattv.ui.player.VideoSharpenMode
import cattv.ui.system.formatCurrentClockHm
import cattv.util.formatViewerCountWanIfNeeded
import cattv.util.normalizeHttpUrl
import cattv.util.suspendRunCatching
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

@Immutable
data class TvQualityOption(
  val label: String,
  val selected: Boolean,
  val onSelect: () -> Unit,
)

private val TOP_BANNER_BRUSH = Brush.verticalGradient(
  colors = listOf(Color(0xD9070B12), Color(0x66070B12), Color.Transparent),
)
private val BOTTOM_DOCK_BRUSH = Brush.verticalGradient(
  colors = listOf(Color.Transparent, Color(0x99060A12), Color(0xE0060A12)),
)
private val CHANNEL_THUMB_SCRIM = Brush.verticalGradient(
  0.45f to Color.Transparent,
  1.0f to Color.Black.copy(alpha = 0.65f),
)

private val TV_DANMAKU_SIZES = listOf("小" to 1.0f, "标准" to 1.2f, "大" to 1.45f, "特大" to 1.75f)
private val TV_DANMAKU_OPACITIES = listOf("100%" to 1.0f, "85%" to 0.85f, "70%" to 0.70f, "50%" to 0.50f)
private val TV_DANMAKU_AREAS = listOf("上1/4" to 0.25f, "半屏" to 0.5f, "3/4屏" to 0.75f, "全屏" to 1.0f)

@Composable
fun TvPlayerOsd(
  osdMode: TvOsdMode,
  bannerOnlyVisible: Boolean,
  focusRequestSignal: Int,
  expandedSection: TvOsdSection,
  onExpandedSectionChange: (TvOsdSection) -> Unit,
  onCloseSubSectionAndRestoreFocus: (TvOsdSection) -> Unit,
  onOpenChannelDrawer: () -> Unit,
  onOpenControlsDock: () -> Unit,
  streamer: Streamer?,
  activeUrl: String?,
  douyuLoggedIn: Boolean,
  bilibiliLoggedIn: Boolean,
  followed: Boolean,
  onToggleFollow: () -> Unit,
  playbackStatsState: State<StreamPlaybackStats>,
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
  temporarySharpen: Boolean,
  onSelectSharpenMode: (VideoSharpenMode) -> Unit,
  renderMode: VideoRenderMode = VideoRenderMode.Auto,
  onSelectRenderMode: (VideoRenderMode) -> Unit = {},
  overscanSafeArea: Boolean = false,
  restoreDockSection: TvOsdSection = TvOsdSection.None,
  restoreDockSectionSignal: Int = 0,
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

  var moreActions by remember(controlsVisible) { mutableStateOf(false) }
  val activeChannelIndex = remember(playlist, streamer?.roomId, streamer?.platform) {
    if (streamer == null) 0
    else playlist.indexOfFirst { it.platform == streamer.platform && it.roomId == streamer.roomId }.coerceAtLeast(0)
  }
  val channelListState = rememberLazyListState()
  val firstVisibleChannelIndex by remember(channelListState) {
    derivedStateOf { channelListState.firstVisibleItemIndex }
  }
  val subRowListState = rememberLazyListState()

  LaunchedEffect(drawerVisible, focusRequestSignal, playlist.size, activeChannelIndex) {
    if (!drawerVisible) {
      drawerHasFocus = false
      return@LaunchedEffect
    }
    if (playlist.isNotEmpty()) {
      suspendRunCatching {
        channelListState.scrollToItem((activeChannelIndex - 2).coerceAtLeast(0))
      }
    }
    requestFocusWithRetry(
      primary = if (playlist.isNotEmpty()) activeChannelFocusRequester else drawerControlsFallbackRequester,
      fallback = if (playlist.isNotEmpty()) fallbackChannelFocusRequester else null,
      hasFocus = { drawerHasFocus },
      maxAttempts = 14,
    )
  }

  LaunchedEffect(controlsVisible, focusRequestSignal) {
    if (!controlsVisible) {
      dockHasFocus = false
      return@LaunchedEffect
    }
    val primaryTarget = when {
      playlist.size > 1 -> channelsBtnFocusRequester
      qualityOptions.size > 1 -> qualityPillFocusRequester
      lineOptions.size > 1 -> linePillFocusRequester
      else -> danmakuPillFocusRequester
    }
    requestFocusWithRetry(
      primary = primaryTarget,
      fallback = reloadFocusRequester,
      hasFocus = { dockHasFocus || subPanelHasFocus },
      maxAttempts = 12,
    )
  }

  // Restore focus directly to the parent dock button when closing an expanded sub-panel.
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
      val requested = runCatching {
        target.requestFocus()
        true
      }.getOrDefault(false)
      if (requested) {
        withFrameNanos { }
        if (dockHasFocus) return@LaunchedEffect
      }
      delay(if (attempt < 4) 18L else 30L)
    }
  }

  // Scroll selected option into view before requesting focus inside expanded sub-panel.
  LaunchedEffect(controlsVisible, expandedSection) {
    if (!controlsVisible || expandedSection == TvOsdSection.None) {
      subPanelHasFocus = false
      return@LaunchedEffect
    }
    val targetScrollIdx = when (expandedSection) {
      TvOsdSection.Quality -> qualityOptions.indexOfFirst { it.selected }.coerceAtLeast(0)
      TvOsdSection.Line -> lineOptions.indexOfFirst { it.selected }.coerceAtLeast(0)
      else -> 0
    }
    if (expandedSection == TvOsdSection.Quality || expandedSection == TvOsdSection.Line) {
      suspendRunCatching { subRowListState.scrollToItem((targetScrollIdx - 1).coerceAtLeast(0)) }
    }
    requestFocusWithRetry(
      primary = selectedSubOptionFocusRequester,
      hasFocus = { subPanelHasFocus },
      maxAttempts = 12,
    )
  }

  Box(
    modifier = modifier
      .fillMaxSize()
      .then(if (overscanSafeArea) Modifier.padding(horizontal = 24.dp, vertical = 16.dp) else Modifier),
  ) {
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
          .background(TOP_BANNER_BRUSH)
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
            val avatar = remember(streamer?.avatarUrl) { normalizeHttpUrl(streamer?.avatarUrl) }
            val badgeColor = streamer?.platform?.let(::platformBrandColor) ?: MaterialTheme.colorScheme.primary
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
                NetworkImage(url = avatar, contentDescription = null, modifier = Modifier.fillMaxSize())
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
                val viewer = remember(streamer?.viewerText) {
                  streamer?.viewerText?.takeIf { it.isNotBlank() }?.let(::formatViewerCountWanIfNeeded)
                }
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
            TvTopTelemetryBadges(
              platform = streamer?.platform,
              activeUrl = activeUrl,
              douyuLoggedIn = douyuLoggedIn,
              bilibiliLoggedIn = bilibiliLoggedIn,
              sharpenMode = sharpenMode,
              playbackStatsState = playbackStatsState,
            )
            TvClockChip(asPill = true)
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
        shadowElevation = 0.dp,
        tonalElevation = 0.dp,
      ) {
        Column(
          modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 18.dp),
          verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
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
            TvClockChip(asPill = false)
          }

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
                  index == firstVisibleChannelIndex -> Modifier.focusRequester(fallbackChannelFocusRequester)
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
          .background(BOTTOM_DOCK_BRUSH)
          .padding(start = 28.dp, end = 28.dp, top = 26.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        if (expandedSection != TvOsdSection.None) {
          Surface(
            shape = RoundedCornerShape(20.dp),
            color = Color(0xF0101829),
            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.14f)),
            shadowElevation = 0.dp,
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
                  LazyRow(state = subRowListState, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    itemsIndexed(qualityOptions, key = { idx, it -> "${it.label}_$idx" }) { idx, opt ->
                      CategoryPill(
                        label = opt.label,
                        selected = opt.selected,
                        onClick = {
                          opt.onSelect()
                          onCloseSubSectionAndRestoreFocus(TvOsdSection.Quality)
                        },
                        modifier = if (idx == targetIdx) Modifier.focusRequester(selectedSubOptionFocusRequester) else Modifier,
                      )
                    }
                  }
                }

                TvOsdSection.Line -> {
                  val targetIdx = lineOptions.indexOfFirst { it.selected }.coerceAtLeast(0)
                  Text("选择 CDN 播放线路", style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold), color = Color.White.copy(alpha = 0.78f))
                  LazyRow(state = subRowListState, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    itemsIndexed(lineOptions, key = { idx, it -> "${it.label}_$idx" }) { idx, opt ->
                      CategoryPill(
                        label = opt.label,
                        selected = opt.selected,
                        onClick = {
                          opt.onSelect()
                          onCloseSubSectionAndRestoreFocus(TvOsdSection.Line)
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
                    modifier = Modifier.fillMaxWidth(),
                  ) {
                    Text(
                      if (temporarySharpen) "本场降档" else "画质增强",
                      style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                      color = Color.White.copy(alpha = 0.78f),
                      modifier = Modifier.width(74.dp),
                    )
                    LazyRow(
                      horizontalArrangement = Arrangement.spacedBy(10.dp),
                      verticalAlignment = Alignment.CenterVertically,
                      modifier = Modifier.weight(1f),
                    ) {
                      itemsIndexed(modes, key = { _, m -> "sharpen_${m.name}" }) { idx, mode ->
                        CategoryPill(
                          label = mode.label,
                          selected = mode == sharpenMode,
                          onClick = { onSelectSharpenMode(mode) },
                          modifier = if (idx == targetIdx) Modifier.focusRequester(selectedSubOptionFocusRequester) else Modifier,
                        )
                      }
                      item(key = "sharpen_hint") {
                        Text(
                          text = if (sharpenMode == VideoSharpenMode.Off) "原画 60fps 优先" else "GPU 单Pass 增强",
                          style = MaterialTheme.typography.labelSmall,
                          color = Color.White.copy(alpha = 0.50f),
                        )
                      }
                    }
                  }
                  Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                  ) {
                    Text(
                      "播放兼容",
                      style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                      color = Color.White.copy(alpha = 0.78f),
                      modifier = Modifier.width(74.dp),
                    )
                    LazyRow(
                      horizontalArrangement = Arrangement.spacedBy(10.dp),
                      verticalAlignment = Alignment.CenterVertically,
                      modifier = Modifier.weight(1f),
                    ) {
                      itemsIndexed(VideoRenderMode.entries, key = { _, m -> "render_${m.name}" }) { _, mode ->
                        CategoryPill(
                          label = mode.label,
                          selected = renderMode == mode,
                          onClick = { onSelectRenderMode(mode) },
                        )
                      }
                      item(key = "render_hint") {
                        TvRenderCompatHint(playbackStatsState = playbackStatsState)
                      }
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
                          onCloseSubSectionAndRestoreFocus(TvOsdSection.Scale)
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
                      TV_DANMAKU_SIZES.forEach { (label, v) ->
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
                      TV_DANMAKU_OPACITIES.forEach { (label, v) ->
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
                      TV_DANMAKU_AREAS.forEach { (label, v) ->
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
          shadowElevation = 0.dp,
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
            if (playlist.size > 1) {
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


            item(key = "dock_reload") {
              TvDockActionButton(
                icon = Icons.Default.Refresh,
                label = "刷新",
                selected = false,
                onClick = onReload,
                modifier = Modifier.focusRequester(reloadFocusRequester),
              )
            }

            item(key = "dock_more") {
              TvDockActionButton(
                icon = Icons.Default.MoreHoriz,
                label = if (moreActions) "收起" else "更多",
                selected = moreActions,
                onClick = {
                  onExpandedSectionChange(TvOsdSection.None)
                  moreActions = !moreActions
                },
              )
            }
            if (moreActions) {
              item(key = "dock_enhance") {
                TvDockActionButton(
                  icon = Icons.Default.AutoAwesome,
                  label = if (sharpenMode == VideoSharpenMode.Off) "画面·兼容" else "增强·${sharpenMode.label}",
                  selected = expandedSection == TvOsdSection.Enhance || sharpenMode != VideoSharpenMode.Off || renderMode != VideoRenderMode.Auto,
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
        }

        Text(
          text = "下键 打开选台列表   ·   频道± 快速换台   ·   菜单/确认 播控   ·   返回 收起",
          style = MaterialTheme.typography.labelSmall,
          color = Color.White.copy(alpha = 0.52f),
        )
      }
    }
  }
}

/** Isolated leaf that reads [playbackStatsState] only while top banner is visible (0Hz recompositions when OSD hidden). */
@Composable
private fun TvTopTelemetryBadges(
  platform: Platform?,
  activeUrl: String?,
  douyuLoggedIn: Boolean,
  bilibiliLoggedIn: Boolean,
  sharpenMode: VideoSharpenMode,
  playbackStatsState: State<StreamPlaybackStats>,
) {
  val stats = playbackStatsState.value
  val qualityLimitHint: String? = when (platform) {
    Platform.Douyu -> if (!douyuLoggedIn && (activeUrl?.contains("_4000") == true || (stats.bitrateKbps in 200..4400 && stats.height >= 1080))) {
      "未登录限4M"
    } else {
      null
    }
    Platform.Bilibili -> if (!bilibiliLoggedIn) "未登录限超清" else null
    else -> null
  }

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
  if (stats.softwareDecodeActive) {
    TvTelemetryChip(
      text = "兼容软解",
      containerColor = Color(0xCC2A1E0A),
      borderColor = Color(0xFFF59E0B).copy(alpha = 0.55f),
      textColor = Color(0xFFFDE68A),
    )
  } else if (stats.colorSafeActive) {
    TvTelemetryChip(
      text = "色彩防过曝",
      containerColor = Color(0xCC1E2914),
      borderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.50f),
      textColor = MaterialTheme.colorScheme.primary,
    )
  }
  if (stats.summaryLabel.isNotBlank()) {
    TvTelemetryChip(
      text = stats.summaryLabel,
      containerColor = Color(0xAA0C1320),
      borderColor = Color.White.copy(alpha = 0.16f),
      textColor = MaterialTheme.colorScheme.primary,
    )
  }
}

@Composable
private fun TvRenderCompatHint(playbackStatsState: State<StreamPlaybackStats>) {
  val stats = playbackStatsState.value
  val activeRenderHint = when {
    stats.softwareDecodeActive -> "当前: 兼容软解"
    stats.colorSafeActive -> "当前: GPU sRGB"
    else -> "当前: 硬解直出"
  }
  Text(
    text = activeRenderHint,
    style = MaterialTheme.typography.labelSmall,
    color = Color.White.copy(alpha = 0.50f),
  )
}

/** Self-contained clock chip so 15s clock updates only recompose this tiny text node. */
@Composable
private fun TvClockChip(asPill: Boolean) {
  var clockText by remember { mutableStateOf(formatCurrentClockHm()) }
  LaunchedEffect(Unit) {
    while (true) {
      clockText = formatCurrentClockHm()
      delay(15_000L)
    }
  }
  if (asPill) {
    TvTelemetryChip(
      text = clockText,
      containerColor = Color(0xAA0C1320),
      borderColor = Color.White.copy(alpha = 0.14f),
      textColor = Color.White.copy(alpha = 0.94f),
    )
  } else {
    Text(
      text = clockText,
      style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
      color = Color.White.copy(alpha = 0.60f),
    )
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
  val scaleState = animateFloatAsState(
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
        val s = scaleState.value
        scaleX = s
        scaleY = s
      }
      .bringIntoViewRequester(bringIntoViewRequester)
      .onFocusChanged { state ->
        val next = state.isFocused
        if (isFocused != next) {
          isFocused = next
          if (next) {
            scope.launch { suspendRunCatching { bringIntoViewRequester.bringIntoView() } }
          }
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
        contentDescription = null,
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
  val scaleState = animateFloatAsState(
    targetValue = if (isFocused) 1.025f else 1.0f,
    animationSpec = spring(
      dampingRatio = Spring.DampingRatioNoBouncy,
      stiffness = Spring.StiffnessMedium,
    ),
    label = "drawerRowScale",
  )

  val shape = RoundedCornerShape(15.dp)
  val cover = remember(streamer.coverUrl, streamer.avatarUrl) {
    normalizeHttpUrl(streamer.coverUrl) ?: normalizeHttpUrl(streamer.avatarUrl)
  }
  val badgeColor = platformBrandColor(streamer.platform)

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
        val s = scaleState.value
        scaleX = s
        scaleY = s
      }
      .bringIntoViewRequester(bringIntoViewRequester)
      .onFocusChanged { state ->
        val next = state.isFocused
        if (isFocused != next) {
          isFocused = next
          if (next) {
            scope.launch { suspendRunCatching { bringIntoViewRequester.bringIntoView() } }
          }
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
      Box(
        modifier = Modifier
          .width(96.dp)
          .aspectRatio(16f / 9f)
          .clip(RoundedCornerShape(10.dp))
          .background(Color(0xFF172233)),
        contentAlignment = Alignment.Center,
      ) {
        Text(
          text = streamer.name.take(1),
          style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Black),
          color = Color.White.copy(alpha = 0.72f),
        )
        if (cover != null) {
          NetworkImage(
            url = cover,
            contentDescription = null,
            modifier = Modifier.fillMaxSize(),
          )
        }

        Box(
          modifier = Modifier
            .matchParentSize()
            .background(CHANNEL_THUMB_SCRIM),
        )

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
            val viewer = remember(streamer.viewerText) {
              streamer.viewerText.takeIf { it.isNotBlank() }?.let(::formatViewerCountWanIfNeeded)
            }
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
