package cattv.ui.components

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.HeartBroken
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import cattv.model.Streamer
import cattv.state.AppState
import cattv.state.SubscribedPartition
import cattv.theme.catTv
import cattv.theme.platformBrandColor
import cattv.ui.system.LocalIsTv
import cattv.util.normalizeHttpUrl
import cattv.ui.screens.FeedFailure

@Immutable
data class CatalogPillOption(
  val key: String,
  val label: String,
)

internal fun catalogFocusBounds(size: IntSize): Rect {
  val margin = size.height * 0.25f
  return Rect(0f, -margin, size.width.toFloat(), size.height + margin)
}

// Keep part of both adjacent rows composed. Otherwise upward D-pad search can
// find only the last cell of the previous row and jump across columns.
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Modifier.keepAdjacentRowsVisible(): Modifier {
  val requester = remember { BringIntoViewRequester() }
  var size by remember { mutableStateOf(IntSize.Zero) }
  var focused by remember { mutableStateOf(false) }
  if (focused) {
    LaunchedEffect(requester, size) {
      if (size != IntSize.Zero) requester.bringIntoView(catalogFocusBounds(size))
    }
  }
  return bringIntoViewRequester(requester).onSizeChanged { size = it }.onFocusChanged { focused = it.isFocused }
}

@Composable
fun PlatformCatalogView(
  appState: AppState,
  platformTitle: String,
  primaryCategories: List<CatalogPillOption>,
  selectedPrimaryKey: String?,
  onSelectPrimary: (String) -> Unit,
  secondaryCategories: List<CatalogPillOption>,
  selectedSecondaryKey: String?,
  onSelectSecondary: (String) -> Unit,
  tertiaryCategories: List<CatalogPillOption> = emptyList(),
  selectedTertiaryKey: String? = null,
  onSelectTertiary: ((String?) -> Unit)? = null,
  currentPartition: SubscribedPartition?,
  rooms: List<Streamer>,
  loading: Boolean,
  loadingMore: Boolean,
  hasMore: Boolean,
  failure: FeedFailure?,
  onRetryAppend: () -> Unit,
  refreshing: Boolean,
  onRefresh: () -> Unit,
  gridState: LazyGridState,
  showAuthAction: Boolean = false,
  authLoggedIn: Boolean = false,
  authPlatformLabel: String = "B站",
  onAuthClick: () -> Unit = {},
  modifier: Modifier = Modifier,
) {
  val isTv = LocalIsTv
  var showSecondaryPickerDialog by remember { mutableStateOf(false) }
  var quickFollowTarget by remember { mutableStateOf<Streamer?>(null) }
  val firstRoomFocusRequester = remember { FocusRequester() }
  val targetRestoreKey = appState.lastFocusedStreamerKey

  val restoreIndex = remember(rooms, rooms.size, targetRestoreKey) {
    if (targetRestoreKey == null) -1
    else rooms.indexOfFirst { appState.streamerKey(it) == targetRestoreKey }
  }
  // Only a pending focus restore needs the exact row. Ordinary scrolling should
  // invalidate the header only on crossing the top boundary, not on every row.
  val pastTop by remember(gridState) { derivedStateOf { gridState.firstVisibleItemIndex > 0 } }
  val fallbackVisibleIndex = if (isTv && targetRestoreKey != null && rooms.isNotEmpty()) {
    gridState.firstVisibleItemIndex.coerceAtMost(rooms.lastIndex)
  } else -1

  val roomFocus = rememberRoomFocus(appState, gridState, restoreIndex,
    !loading && !appState.platformSwitchLoading, firstRoomFocusRequester)
  var gridFocused by remember { mutableStateOf(false) }
  // A stable viewport avoids remeasuring the grid when the first row leaves the screen.
  val fixedHeader = cattv.ui.system.LocalDeviceProfile.current.fixedCatalogHeader
  val compact = isTv && appState.preferences.compactHeader && !fixedHeader && gridFocused && pastTop

  if (showSecondaryPickerDialog && secondaryCategories.isNotEmpty()) {
    TvCategoryPickerDialog(
      title = "选择 $platformTitle 分类",
      items = secondaryCategories,
      selectedKey = selectedSecondaryKey,
      onSelect = { key ->
        onSelectSecondary(key)
        showSecondaryPickerDialog = false
      },
      onDismissRequest = { showSecondaryPickerDialog = false },
    )
  }

  quickFollowTarget?.let { target ->
    CatalogStreamerQuickFollowDialog(
      streamer = target,
      followed = appState.isFollowed(target),
      onDismiss = { quickFollowTarget = null },
      onWatch = {
        quickFollowTarget = null
        appState.openPlayer(
          streamer = target,
          partition = currentPartition,
          playlist = rooms,
        )
      },
      onToggleFollow = {
        appState.toggleFollow(target)
        quickFollowTarget = null
      },
    )
  }

  val hasSubscribedForPlatform = appState.subscribedPartitions.any { it.platform == appState.selectedPlatform }

  PrefetchCovers(gridState, rooms)
  val bodyContent: @Composable () -> Unit = {
    Column(
      modifier = Modifier
        .fillMaxSize()
        .padding(
          start = if (isTv) 30.dp else 14.dp,
          end = if (isTv) 30.dp else 14.dp,
          top = if (fixedHeader) 10.dp else if (isTv) 26.dp else 6.dp,
        ),
    ) {
      if (compact) {
        Text(
          listOfNotNull(platformTitle, currentPartition?.name, "↑ 返回分类").joinToString("   /   "),
          style = MaterialTheme.typography.titleSmall, color = MaterialTheme.catTv.textSecondary,
          maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
      }
      // Keep the controls composed so D-pad Up can reach them even when the banner is condensed.
      if (isTv && !compact) {
        // 10-foot header: brand bar + platform title + current partition breadcrumb, actions grouped on the right.
        ScreenHeader(
          title = platformTitle,
          subtitle = if (fixedHeader) null else currentPartition?.name?.let { "正在浏览 · $it" },
          brandColor = platformBrandColor(appState.selectedPlatform),
          trailing = {
            if (showAuthAction) {
              HeaderAction(
                label = if (authLoggedIn) "${authPlatformLabel}已登录" else "${authPlatformLabel}扫码登录",
                icon = if (authLoggedIn) Icons.Default.CheckCircle else Icons.Default.QrCode2,
                emphasized = !authLoggedIn,
                onClick = onAuthClick,
              )
            }
            if (hasSubscribedForPlatform) {
              HeaderAction(
                label = if (appState.simpleModeForSelectedPlatform) "全部分区" else "我的分区",
                icon = Icons.Default.Dashboard,
                emphasized = appState.simpleModeForSelectedPlatform,
                onClick = appState::toggleSimpleModeForSelectedPlatform,
              )
            }
            if (currentPartition != null) {
              val subscribed = appState.isPartitionSubscribed(currentPartition)
              HeaderAction(
                label = if (subscribed) "已收藏" else "收藏分区",
                icon = if (subscribed) Icons.Default.Star else Icons.Default.StarBorder,
                emphasized = subscribed,
                onClick = { appState.togglePartition(currentPartition) },
              )
            }
            HeaderAction(
              label = if (refreshing || loading) "刷新中…" else "刷新",
              icon = Icons.Default.Refresh,
              onClick = onRefresh,
            )
          },
        )
        Spacer(modifier = Modifier.height(if (fixedHeader) 4.dp else 16.dp))
      }

      // Row 1: Primary Categories (Cate1) — text tabs on TV for a clear top-level hierarchy
      if (primaryCategories.isNotEmpty() && (!compact || secondaryCategories.isEmpty())) {
        if (isTv) {
          CatTvTabRow(
            options = primaryCategories,
            selectedKey = selectedPrimaryKey,
            onSelect = onSelectPrimary,
          )
        } else {
          LazyRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
          ) {
            items(primaryCategories, key = { it.key }) { c1 ->
              CategoryPill(
                label = c1.label,
                selected = c1.key == selectedPrimaryKey,
                onClick = { onSelectPrimary(c1.key) },
              )
            }
          }
        }
      }

      if (isTv) {
        // Row 2 on TV: Direct 1-click Secondary Categories (Cate2) + "全部分类" dialog trigger
        if (secondaryCategories.isNotEmpty()) {
          Spacer(modifier = Modifier.height(8.dp))
          val inlinePreview = remember(secondaryCategories, selectedSecondaryKey) {
            val base = secondaryCategories.take(18).toMutableList()
            val sel = secondaryCategories.firstOrNull { it.key == selectedSecondaryKey }
            if (sel != null && base.none { it.key == sel.key }) {
              base.add(0, sel)
            }
            base
          }
          LazyRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(horizontal = 2.dp, vertical = 4.dp),
            modifier = Modifier.fillMaxWidth(),
          ) {
            if (secondaryCategories.size > 8) {
              item(key = "__all_cate2_picker__") {
                CategoryPill(
                  label = "全部分类 ${secondaryCategories.size}",
                  selected = false,
                  leadingIcon = Icons.Default.GridView,
                  compact = true,
                  onClick = { showSecondaryPickerDialog = true },
                )
              }
            }
            items(inlinePreview, key = { it.key }) { c2 ->
              CategoryPill(
                label = c2.label,
                selected = c2.key == selectedSecondaryKey,
                compact = true,
                onClick = { onSelectSecondary(c2.key) },
              )
            }
          }
        }
      } else {
        // Mobile compact secondary selector row
        Spacer(modifier = Modifier.height(4.dp))
        val selectedSecondaryLabel = secondaryCategories.firstOrNull { it.key == selectedSecondaryKey }?.label
          ?: currentPartition?.name
          ?: "选择分类"
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
          ) {
            Text(
              text = "当前:",
              style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
              color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f),
            )
            Text(
              text = selectedSecondaryLabel,
              style = MaterialTheme.typography.titleMedium,
              color = MaterialTheme.colorScheme.primary,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
              modifier = Modifier
                .weight(1f, fill = false)
                .clickable(enabled = secondaryCategories.isNotEmpty()) {
                  showSecondaryPickerDialog = true
                },
            )
            if (secondaryCategories.isNotEmpty()) {
              IconButton(onClick = { showSecondaryPickerDialog = true }) {
                Icon(imageVector = Icons.Default.MoreHoriz, contentDescription = "更多分类")
              }
            }
          }

          if (currentPartition != null) {
            val subscribed = appState.isPartitionSubscribed(currentPartition)
            TextButton(onClick = { appState.togglePartition(currentPartition) }) {
              Text(text = if (subscribed) "已收藏" else "收藏分区")
            }
          }
        }
      }

      // Row 3 (Optional): Tertiary tag chips (e.g. Douyu Cate3)
      if (!compact && tertiaryCategories.isNotEmpty() && onSelectTertiary != null) {
        Spacer(modifier = Modifier.height(4.dp))
        LazyRow(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          contentPadding = PaddingValues(horizontal = 2.dp, vertical = 4.dp),
        ) {
          item(key = "__tertiary_all__") {
            CategoryPill(
              label = "全部",
              selected = selectedTertiaryKey == null,
              compact = true,
              onClick = { onSelectTertiary(null) },
            )
          }
          items(tertiaryCategories, key = { it.key }) { c3 ->
            CategoryPill(
              label = c3.label,
              selected = c3.key == selectedTertiaryKey,
              compact = true,
              onClick = { onSelectTertiary(c3.key) },
            )
          }
        }
      }

      Spacer(modifier = Modifier.height(if (fixedHeader) 4.dp else if (isTv) 12.dp else 8.dp))

      if (failure == FeedFailure.Refresh) {
        CategoryPill("刷新失败 · 保留上次内容，点击重试", false, onRefresh, compact = true)
      }
      LazyVerticalGrid(
        modifier = Modifier.fillMaxSize().then(if (fixedHeader) Modifier else Modifier.onFocusChanged { gridFocused = it.hasFocus }),
        state = gridState,
        columns = appState.preferences.grid(isTv),
        contentPadding = PaddingValues(
          start = if (isTv) 6.dp else 0.dp,
          end = if (isTv) 6.dp else 0.dp,
          top = if (isTv) 14.dp else 0.dp,
          bottom = if (isTv) 32.dp else 12.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(if (isTv) 22.dp else 10.dp),
        horizontalArrangement = Arrangement.spacedBy(if (isTv) 20.dp else 10.dp),
      ) {
        if (loading || appState.platformSwitchLoading) {
          val skeletonCount = if (isTv) 8 else 6
          items(skeletonCount, contentType = { "placeholder" }, span = { GridItemSpan(1) }) {
            StreamerCardSkeleton()
          }
        } else if (rooms.isEmpty()) {
          item(span = { GridItemSpan(maxLineSpan) }) {
            Box(
              modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 56.dp),
              contentAlignment = Alignment.Center,
            ) {
              Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
              ) {
                Text(
                  text = if (failure != null) "加载失败，请检查网络后重试" else "当前分类暂无开播房间",
                  style = MaterialTheme.typography.bodyLarge,
                  color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                )
                CategoryPill(
                  modifier = Modifier.focusRequester(firstRoomFocusRequester),
                  label = "重新加载",
                  selected = true,
                  onClick = onRefresh,
                )
              }
            }
          }
        } else {
          items(rooms.size, contentType = { "room" }, key = { "${rooms[it].platform.name}:${rooms[it].roomId}" }, span = { GridItemSpan(1) }) { index ->
            val streamer = rooms[index]
            val focusMod = when {
              index == restoreIndex -> roomFocus.modifier
              index == fallbackVisibleIndex -> Modifier.focusRequester(firstRoomFocusRequester)
              else -> Modifier
            }
            StreamerCard(
              streamer = streamer,
              followed = appState.isFollowed(streamer),
              onClick = {
                appState.openPlayer(
                  streamer = streamer,
                  partition = currentPartition,
                  playlist = rooms,
                )
              },
              onMenuAction = if (isTv) ({ quickFollowTarget = streamer }) else null,
              modifier = if (isTv) focusMod.keepAdjacentRowsVisible() else focusMod,
            )
          }

          item(span = { GridItemSpan(maxLineSpan) }) {
            Box(
              modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp),
              contentAlignment = Alignment.Center,
            ) {
              when {
                failure == FeedFailure.Append -> CategoryPill("加载失败 · 重试本页", false, onRetryAppend)
                loadingMore -> Text(
                  text = "正在加载更多直播间…",
                  style = MaterialTheme.typography.bodyMedium,
                  color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                )
                hasMore -> Text(
                  text = if (isTv) "继续向下浏览自动加载更多 · 长按 OK / 菜单键可快捷关注" else "继续滑动加载更多",
                  style = MaterialTheme.typography.labelMedium,
                  color = MaterialTheme.catTv.textTertiary,
                )
                else -> Text("已浏览全部直播间", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.catTv.textTertiary)
              }
            }
          }
        }
      }
    }
  }

  if (isTv) {
    Box(modifier = modifier.fillMaxSize()) {
      bodyContent()
    }
  } else {
    PullToRefreshBox(
      refreshing = refreshing,
      onRefresh = onRefresh,
      modifier = modifier.fillMaxSize(),
    ) {
      bodyContent()
    }
  }
}

@Composable
fun CatalogStreamerQuickFollowDialog(
  streamer: Streamer,
  followed: Boolean,
  onDismiss: () -> Unit,
  onWatch: () -> Unit,
  onToggleFollow: () -> Unit,
  onRemoveHistory: (() -> Unit)? = null,
) {
  val firstFocusRequester = remember { FocusRequester() }
  var dialogHasFocus by remember { mutableStateOf(false) }

  TvDialogFocusEffect(
    primary = firstFocusRequester,
    hasFocus = { dialogHasFocus },
  )

  Dialog(onDismissRequest = onDismiss) {
    CatTvDialogCard(
      modifier = Modifier
        .widthIn(max = 420.dp)
        .fillMaxWidth()
        .onFocusChanged { dialogHasFocus = it.hasFocus },
    ) {
      Column(
        modifier = Modifier.padding(22.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
      ) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
          val avatar = normalizeHttpUrl(streamer.avatarUrl)
          Box(
            modifier = Modifier
              .size(52.dp)
              .clip(CircleShape)
              .background(MaterialTheme.catTv.surfaceMuted),
            contentAlignment = Alignment.Center,
          ) {
            if (avatar != null) {
              NetworkImage(url = avatar, contentDescription = streamer.name, modifier = Modifier.fillMaxSize())
            } else {
              Text(text = streamer.name.take(1), style = MaterialTheme.typography.titleMedium)
            }
          }
          Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
              text = streamer.name,
              style = MaterialTheme.typography.titleLarge,
              color = MaterialTheme.catTv.textPrimary,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
            Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              if (streamer.isLive) LiveBadge()
              Text(
                text = "${streamer.platform.title} · 房间 ${streamer.roomId}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.catTv.textSecondary,
              )
            }
          }
        }

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          CatTvMenuItem(
            label = "进入直播间观看",
            icon = Icons.Default.PlayArrow,
            highlighted = true,
            onClick = onWatch,
            modifier = Modifier.focusRequester(firstFocusRequester),
          )
          CatTvMenuItem(
            label = if (followed) "取消关注该主播" else "关注该主播",
            icon = if (followed) Icons.Default.HeartBroken else Icons.Default.FavoriteBorder,
            danger = followed,
            onClick = onToggleFollow,
          )
          if (onRemoveHistory != null) {
            CatTvMenuItem(
              label = "从最近观看移除", icon = Icons.Default.MoreHoriz,
              danger = true, onClick = onRemoveHistory,
            )
          }
        }
        KeyHint(text = "按返回键关闭", modifier = Modifier.align(Alignment.CenterHorizontally))
      }
    }
  }
}
