package cattv.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items as lazyItems
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.HeartBroken
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.VerticalAlignTop
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.zIndex
import cattv.model.Platform
import cattv.model.Streamer
import cattv.state.AppState
import cattv.theme.catTv
import androidx.compose.foundation.lazy.rememberLazyListState
import cattv.ui.components.rememberRoomFocus
import cattv.ui.components.CategoryPill
import cattv.ui.components.CatTvDialogCard
import cattv.ui.components.CatTvMenuItem
import cattv.ui.components.HeaderAction
import cattv.ui.components.HomeStreamerCard
import cattv.ui.components.KeyHint
import cattv.ui.components.LiveBadge
import cattv.ui.components.NetworkImage
import cattv.ui.components.PullToRefreshBox
import cattv.ui.components.ScreenHeader
import cattv.ui.components.SectionLabel
import cattv.ui.components.TvDialogFocusEffect
import cattv.ui.components.tvFocusRing
import cattv.ui.components.tvMenuKeySupport
import cattv.ui.system.LocalIsTv
import cattv.util.normalizeHttpUrl
import cattv.util.suspendRunCatching
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun HomeScreen(
  appState: AppState,
  modifier: Modifier = Modifier,
) {
  val isTv = LocalIsTv
  val items = appState.followedStreamers
  val snapshot = items.toList()
  val pinnedKeys = appState.pinnedFollowedStreamerKeys.toList()
  val recent = appState.recentlyWatched
  val selectedFilter = if (snapshot.isEmpty() && recent.isNotEmpty()) "recent" else appState.homeFilter
  val feed = remember(snapshot, pinnedKeys, recent, selectedFilter) {
    HomeFeed(snapshot, pinnedKeys, recent, selectedFilter, appState::streamerKey)
  }
  val allLiveStreamers = feed.live
  val pinnedStreamers = feed.pinned
  val liveGridItems = feed.visibleLive
  val offlineGridItems = feed.visibleOffline
  val collapsed = appState.preferences.hideOffline && liveGridItems.isNotEmpty()
  val availablePlatforms = remember(feed) { Platform.entries.filter { it != Platform.Custom && it in feed.total } }
  val showHint = remember { isTv && appState.preferences.hintViews < 3 }
  LaunchedEffect(showHint, items.isEmpty()) {
    if (showHint && items.isNotEmpty()) {
      delay(3_000)
      appState.updatePreferences(appState.preferences.copy(hintViews = appState.preferences.hintViews + 1))
    }
  }
  LaunchedEffect(feed) {
    if (selectedFilter == "recent" && recent.isEmpty() ||
      selectedFilter == "live" && (feed.live.isEmpty() || feed.live.size == snapshot.size) ||
      selectedFilter !in listOf("all", "live", "recent") && availablePlatforms.none { it.name == selectedFilter }) {
      appState.homeFilter = "all"
    }
  }

  var showPinnedPicker by remember { mutableStateOf(false) }
  var quickActionTarget by remember { mutableStateOf<Streamer?>(null) }
  var refreshing by remember { mutableStateOf(false) }
  val scope = rememberCoroutineScope()
  val (savedScrollIndex, savedScrollOffset) = remember { appState.getScrollPosition("home") }
  val gridState = rememberLazyGridState(
    initialFirstVisibleItemIndex = savedScrollIndex,
    initialFirstVisibleItemScrollOffset = savedScrollOffset,
  )
  val firstCardFocusRequester = remember { FocusRequester() }
  val hasPinnedRow = pinnedStreamers.isNotEmpty() || (!isTv && selectedFilter == "all")
  val hasLiveHeader = !feed.showingRecent && liveGridItems.isNotEmpty() && (offlineGridItems.isNotEmpty() || isTv)
  val firstVisibleIndex by remember(gridState, isTv) {
    derivedStateOf { if (isTv && appState.lastFocusedStreamerKey != null) gridState.firstVisibleItemIndex else 0 }
  }
  val fallbackCardKey = remember(firstVisibleIndex, pinnedStreamers, liveGridItems, offlineGridItems, hasPinnedRow, hasLiveHeader) {
    val pinnedEnd = if (hasPinnedRow) 1 else 0
    val liveHeaderIdx = pinnedEnd
    val liveStart = pinnedEnd + if (hasLiveHeader) 1 else 0
    val liveEnd = liveStart + liveGridItems.size
    val offlineHeaderIdx = liveEnd
    val offlineStart = liveEnd + if (offlineGridItems.isNotEmpty()) 1 else 0
    val offlineEnd = offlineStart + offlineGridItems.size

    val streamer = when {
      firstVisibleIndex < pinnedEnd && pinnedStreamers.isNotEmpty() -> pinnedStreamers.first()
      liveGridItems.isNotEmpty() && firstVisibleIndex <= liveHeaderIdx -> liveGridItems.first()
      firstVisibleIndex in liveStart until liveEnd -> liveGridItems[firstVisibleIndex - liveStart]
      offlineGridItems.isNotEmpty() && firstVisibleIndex <= offlineHeaderIdx -> offlineGridItems.first()
      firstVisibleIndex in offlineStart until offlineEnd -> offlineGridItems[firstVisibleIndex - offlineStart]
      else -> offlineGridItems.lastOrNull() ?: liveGridItems.lastOrNull() ?: pinnedStreamers.firstOrNull()
    }
    streamer?.let(appState::streamerKey)
  }

  DisposableEffect(Unit) {
    onDispose {
      appState.updateCatalogScrollPosition(
        cacheKey = "home",
        firstVisibleIndex = gridState.firstVisibleItemIndex,
        firstVisibleOffset = gridState.firstVisibleItemScrollOffset,
      )
    }
  }

  val targetRestoreKey = appState.lastFocusedStreamerKey
  val pinnedState = rememberLazyListState()
  val targetPin = remember(pinnedStreamers, targetRestoreKey) {
    if (targetRestoreKey == null) -1 else pinnedStreamers.indexOfFirst { appState.streamerKey(it) == targetRestoreKey }
  }
  val targetIndex = remember(feed, targetRestoreKey, collapsed) {
    val start = (if (hasPinnedRow) 1 else 0) + (if (hasLiveHeader) 1 else 0)
    when {
      targetRestoreKey == null -> -1
      targetPin >= 0 -> 0
      else -> {
        val liveIndex = liveGridItems.indexOfFirst { appState.streamerKey(it) == targetRestoreKey }
        if (liveIndex >= 0) start + liveIndex else {
          val inactive = offlineGridItems.indexOfFirst { appState.streamerKey(it) == targetRestoreKey }
          if (inactive < 0 || collapsed) -1 else start + liveGridItems.size + 1 + inactive
        }
      }
    }
  }
  val roomFocus = rememberRoomFocus(appState, gridState, targetIndex, true, firstCardFocusRequester) {
    if (targetPin >= 0) pinnedState.scrollToItem(targetPin)
  }
  DisposableEffect(appState, gridState, pinnedState) {
    appState.visibleFollowKeys = {
      buildSet {
        for (item in gridState.layoutInfo.visibleItemsInfo) {
          if (item.key == "__pinned_row__") {
            for (pin in pinnedState.layoutInfo.visibleItemsInfo) (pin.key as? String)?.let { add(it) }
          } else (item.key as? String)?.let { add(it) }
        }
      }
    }
    onDispose { appState.visibleFollowKeys = null }
  }
  fun filterBy(value: String) {
    appState.homeFilter = value
    scope.launch { gridState.scrollToItem(0) }
  }

  var draggingKey by remember { mutableStateOf<String?>(null) }
  var dragOffset by remember { mutableStateOf(Offset.Zero) }
  val latestUnpinnedItems by rememberUpdatedState(feed.gridByKey)

  fun triggerRefresh() {
    if (refreshing) return
    refreshing = true
    scope.launch {
      try {
        suspendRunCatching { appState.refreshFollowedStreamerCards() }
      } finally {
        refreshing = false
      }
    }
  }

  if (items.isEmpty() && recent.isEmpty()) {
    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
      Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
      ) {
        Box(
          modifier = Modifier
            .size(if (isTv) 76.dp else 60.dp)
            .clip(CircleShape)
            .background(MaterialTheme.catTv.accentSoft),
          contentAlignment = Alignment.Center,
        ) {
          Icon(
            imageVector = Icons.Default.FavoriteBorder,
            contentDescription = null,
            tint = MaterialTheme.catTv.accent,
            modifier = Modifier.size(if (isTv) 34.dp else 28.dp),
          )
        }
        Text(
          text = "还没有关注的主播",
          style = if (isTv) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.titleMedium,
          color = MaterialTheme.catTv.textPrimary,
        )
        if (isTv) {
          Text(
            text = "从左侧平台浏览直播并关注，或在「多端同步」中从手机 / 电脑一键导入",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.catTv.textSecondary,
          )
          Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            CategoryPill(
              label = "浏览斗鱼直播",
              selected = true,
              onClick = { appState.selectPlatform(Platform.Douyu) },
            )
            CategoryPill(
              label = "局域网同步导入",
              selected = false,
              onClick = { appState.openSync() },
            )
          }
        }
      }
    }
    return
  }

  val canDragReorder = !isTv && selectedFilter == "all"

  @Composable
  fun RenderFollowedCard(streamer: Streamer) {
    val itemKey = appState.streamerKey(streamer)
    val isRestoreTarget = isTv && targetRestoreKey == itemKey
    val isFallbackFirst = isTv && !isRestoreTarget && itemKey == fallbackCardKey
    val isDragging = canDragReorder && draggingKey == itemKey
    val latestStreamer by rememberUpdatedState(streamer)

    HomeStreamerCard(
      streamer = streamer,
      followed = appState.isFollowed(streamer),
      historical = feed.showingRecent && !appState.isFollowed(streamer),
      onClick = {
        if (draggingKey == null) {
          appState.openPlayer(streamer, playlist = feed.playlist)
        }
      },
      onToggleFollow = { appState.toggleFollow(streamer) },
      onMenuAction = if (isTv || feed.showingRecent) ({ quickActionTarget = streamer }) else null,
      modifier = Modifier
        .then(
          when {
            isRestoreTarget -> roomFocus.modifier
            isFallbackFirst -> Modifier.focusRequester(firstCardFocusRequester)
            else -> Modifier
          },
        )
        .then(
          if (isDragging) {
            Modifier
              .zIndex(2f)
              .offset { IntOffset(dragOffset.x.toInt(), dragOffset.y.toInt()) }
          } else {
            Modifier
          },
        )
        .then(
          if (!canDragReorder) {
            Modifier
          } else {
            Modifier.pointerInput(itemKey) {
              var reorderedDuringDrag = false
              detectDragGesturesAfterLongPress(
                onDragStart = {
                  reorderedDuringDrag = false
                  draggingKey = itemKey
                  dragOffset = Offset.Zero
                },
                onDragCancel = {
                  draggingKey = null
                  dragOffset = Offset.Zero
                  if (reorderedDuringDrag) {
                    reorderedDuringDrag = false
                    appState.persistFollowedStreamers()
                  }
                },
                onDragEnd = {
                  draggingKey = null
                  dragOffset = Offset.Zero
                  if (reorderedDuringDrag) {
                    reorderedDuringDrag = false
                    appState.persistFollowedStreamers()
                  }
                },
                onDrag = { change, dragAmount ->
                  change.consume()
                  if (draggingKey != itemKey) return@detectDragGesturesAfterLongPress
                  dragOffset += dragAmount

                  val draggingInfo = gridState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == itemKey }
                    ?: return@detectDragGesturesAfterLongPress

                  val draggingCenter = Offset(
                    x = draggingInfo.offset.x + dragOffset.x + draggingInfo.size.width / 2f,
                    y = draggingInfo.offset.y + dragOffset.y + draggingInfo.size.height / 2f,
                  )

                  val currentUnpinned = latestUnpinnedItems
                  val currentIsLive = latestStreamer.isLive
                  val targetInfo = gridState.layoutInfo.visibleItemsInfo.firstOrNull { info ->
                    val targetKey = info.key as? String ?: return@firstOrNull false
                    if (targetKey == itemKey || !targetKey.contains(':')) return@firstOrNull false
                    val candidate = currentUnpinned[targetKey]
                      ?: return@firstOrNull false
                    if (candidate.isLive != currentIsLive) return@firstOrNull false
                    val left = info.offset.x.toFloat()
                    val top = info.offset.y.toFloat()
                    val right = left + info.size.width
                    val bottom = top + info.size.height
                    draggingCenter.x in left..right && draggingCenter.y in top..bottom
                  } ?: return@detectDragGesturesAfterLongPress

                  val targetKey = targetInfo.key as? String ?: return@detectDragGesturesAfterLongPress
                  val fromBase = items.indexOfFirst { appState.streamerKey(it) == itemKey }
                  val toBase = items.indexOfFirst { appState.streamerKey(it) == targetKey }
                  if (fromBase < 0 || toBase < 0 || fromBase == toBase) return@detectDragGesturesAfterLongPress

                  val diff = Offset(
                    x = (draggingInfo.offset.x - targetInfo.offset.x).toFloat(),
                    y = (draggingInfo.offset.y - targetInfo.offset.y).toFloat(),
                  )
                  appState.moveFollowedStreamer(fromIndex = fromBase, toIndex = toBase, persist = false)
                  reorderedDuringDrag = true
                  dragOffset += diff
                },
              )
            }
          },
        ),
    )
  }

  val gridContent: @Composable () -> Unit = {
    Column(
      modifier = Modifier
        .fillMaxSize()
        .then(
          if (isTv) Modifier.padding(start = 30.dp, end = 30.dp, top = 26.dp)
          else Modifier,
        ),
    ) {
      if (isTv) {
        ScreenHeader(
          title = if (feed.showingRecent) "最近观看" else "我的关注",
          subtitle = if (feed.showingRecent) {
            "本机保存 ${recent.size} 个房间 · 进入时检查开播状态"
          } else if (allLiveStreamers.isNotEmpty()) {
            "${allLiveStreamers.size} 位正在直播 · 共 ${items.size} 位关注"
          } else {
            "共 ${items.size} 位关注 · 暂无主播开播"
          },
          brandColor = MaterialTheme.colorScheme.primary,
          modifier = Modifier.padding(bottom = 6.dp),
          trailing = {
            if (feed.showingRecent) {
              liveGridItems.firstOrNull()?.let { last ->
                HeaderAction("继续观看", Icons.Default.PlayArrow, onClick = { appState.openPlayer(last, playlist = feed.playlist) })
              }
            } else {
              HeaderAction(
                label = "置顶管理",
                icon = Icons.Default.PushPin,
                onClick = { showPinnedPicker = true },
              )
              HeaderAction(
                label = if (refreshing) "刷新中…" else "刷新状态",
                icon = Icons.Default.Refresh,
                onClick = ::triggerRefresh,
              )
            }
          },
        )
        if (showHint && !feed.showingRecent) KeyHint(
          text = "在卡片上长按 OK 键或按菜单键，可快速置顶 / 排序 / 取消关注",
          modifier = Modifier.padding(start = 16.dp, bottom = 14.dp),
        )
      }

      // Keep recent rooms available even before the first follow.
      if (snapshot.isNotEmpty() && (recent.isNotEmpty() || availablePlatforms.size > 1 || snapshot.size >= 4 || selectedFilter != "all")) {
        LazyRow(
          horizontalArrangement = Arrangement.spacedBy(if (isTv) 10.dp else 8.dp),
          contentPadding = if (isTv) {
            PaddingValues(start = 2.dp, end = 2.dp, top = 4.dp, bottom = 14.dp)
          } else {
            PaddingValues(start = 18.dp, end = 18.dp, top = 2.dp, bottom = 8.dp)
          },
          modifier = Modifier.fillMaxWidth(),
        ) {
          if (items.isNotEmpty()) item(key = "filter_all") {
            CategoryPill(
              label = "全部 ${snapshot.size}",
              selected = selectedFilter == "all",
              onClick = { filterBy("all") },
              compact = true,
            )
          }
          if (recent.isNotEmpty()) {
            item(key = "filter_recent") {
              CategoryPill("最近观看", feed.showingRecent, { filterBy("recent") }, compact = true)
            }
          }
          if (allLiveStreamers.isNotEmpty() && allLiveStreamers.size < snapshot.size) {
            item(key = "filter_live") {
              CategoryPill(
                label = "直播中 ${allLiveStreamers.size}",
                selected = selectedFilter == "live",
                onClick = { filterBy("live") },
                compact = true,
              )
            }
          }
          lazyItems(availablePlatforms, key = { "filter_${it.name}" }) { pf ->
            val pfCount = feed.total[pf] ?: 0
            val pfLive = feed.liveCounts[pf] ?: 0
            val badge = if (pfLive > 0) "${pf.title} $pfLive/$pfCount" else "${pf.title} $pfCount"
            CategoryPill(
              label = badge,
              selected = selectedFilter == pf.name,
              onClick = { filterBy(pf.name) },
              compact = true,
            )
          }
        }
      }

      LazyVerticalGrid(
        modifier = Modifier.fillMaxSize(),
        state = gridState,
        columns = appState.preferences.grid(isTv),
        contentPadding = if (isTv) {
          PaddingValues(start = 6.dp, end = 6.dp, top = 4.dp, bottom = 28.dp)
        } else {
          PaddingValues(start = 18.dp, end = 18.dp, top = 4.dp, bottom = 92.dp)
        },
        horizontalArrangement = Arrangement.spacedBy(if (isTv) 18.dp else 16.dp),
        verticalArrangement = Arrangement.spacedBy(if (isTv) 18.dp else 14.dp),
      ) {
        if (pinnedStreamers.isNotEmpty() || (!isTv && selectedFilter == "all")) {
          item(key = "__pinned_row__", span = { GridItemSpan(maxLineSpan) }) {
            LazyRow(
              state = pinnedState,
              horizontalArrangement = Arrangement.spacedBy(if (isTv) 14.dp else 8.dp),
              contentPadding = PaddingValues(vertical = if (isTv) 4.dp else 0.dp),
              modifier = Modifier.fillMaxWidth(),
            ) {
              lazyItems(pinnedStreamers, key = { appState.streamerKey(it) }) { streamer ->
                val pinnedKey = appState.streamerKey(streamer)
                val isRestorePinned = isTv && targetRestoreKey == pinnedKey
                val isFallbackPinned = isTv && !isRestorePinned && pinnedKey == fallbackCardKey
                PinnedAvatarItem(
                  nickname = streamer.name,
                  avatarUrl = streamer.avatarUrl,
                  isLive = streamer.isLive,
                  isTv = isTv,
                  onClick = { appState.openPlayer(streamer, playlist = feed.playlist) },
                  onMenuAction = if (isTv) ({ quickActionTarget = streamer }) else null,
                  modifier = when {
                    isRestorePinned -> roomFocus.modifier
                    isFallbackPinned -> Modifier.focusRequester(firstCardFocusRequester)
                    else -> Modifier
                  },
                )
              }
              if (!isTv && selectedFilter == "all") {
                item(key = "pinned-add") {
                  PinnedAddItem(onClick = { showPinnedPicker = true })
                }
              }
            }
          }
        }

        if (liveGridItems.isEmpty() && offlineGridItems.isEmpty() && pinnedStreamers.isEmpty()) {
          item(key = "__empty_filtered__", span = { GridItemSpan(maxLineSpan) }) {
            Box(
              modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 48.dp),
              contentAlignment = Alignment.Center,
            ) {
              Text(
                text = "当前筛选条件下暂无主播",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
              )
            }
          }
        }

        if (liveGridItems.isNotEmpty()) {
          if (hasLiveHeader) {
            item(key = "__header_live__", span = { GridItemSpan(maxLineSpan) }) {
              SectionGroupHeader(
                title = "正在直播",
                count = liveGridItems.size,
                isLiveSection = true,
              )
            }
          }
          itemsIndexed(
            liveGridItems,
            contentType = { _, _ -> "room" },
            key = { _, it -> appState.streamerKey(it) },
          ) { _, streamer ->
            RenderFollowedCard(streamer)
          }
        }

        if (offlineGridItems.isNotEmpty()) {
          item(key = "__header_offline__", span = { GridItemSpan(maxLineSpan) }) {
            if (liveGridItems.isEmpty()) {
              SectionGroupHeader("暂未开播", offlineGridItems.size, false)
            } else Row {
              CategoryPill(
                label = "暂未开播  ${offlineGridItems.size}   " + if (collapsed) "展开 ▾" else "收起 ▴",
                selected = false,
                onClick = { appState.updatePreferences(appState.preferences.copy(hideOffline = !collapsed)) },
                compact = true,
              )
            }
          }
          if (!collapsed) itemsIndexed(
            offlineGridItems,
            contentType = { _, _ -> "room" },
            key = { _, it -> appState.streamerKey(it) },
          ) { _, streamer ->
            RenderFollowedCard(streamer)
          }
        }

        item(key = "__bottom_spacer__", span = { GridItemSpan(maxLineSpan) }) {
          Spacer(modifier = Modifier.height(8.dp))
        }
      }
    }
  }

  if (isTv || feed.showingRecent) {
    Box(modifier = modifier.fillMaxSize()) {
      gridContent()
    }
  } else {
    PullToRefreshBox(
      refreshing = refreshing,
      onRefresh = ::triggerRefresh,
      modifier = modifier.fillMaxSize(),
    ) {
      gridContent()
    }
  }

  if (showPinnedPicker) {
    PinnedStreamerPickerDialog(
      items = feed.sorted,
      initialSelectedKeys = pinnedKeys,
      onDismiss = { showPinnedPicker = false },
      onConfirm = { keys ->
        appState.setPinnedFollowedStreamers(keys)
        showPinnedPicker = false
      },
    )
  }

  quickActionTarget?.let { target ->
    if (feed.showingRecent) {
      cattv.ui.components.CatalogStreamerQuickFollowDialog(
        streamer = target,
        followed = appState.isFollowed(target),
        onDismiss = { quickActionTarget = null },
        onWatch = { quickActionTarget = null; appState.openPlayer(target, playlist = feed.playlist) },
        onRemoveHistory = { appState.removeRecentlyWatched(target); quickActionTarget = null },
        onToggleFollow = { appState.toggleFollow(target); quickActionTarget = null },
      )
    } else StreamerQuickActionDialog(
      streamer = target,
      isPinned = appState.isPinned(target),
      onDismiss = { quickActionTarget = null },
      onWatch = {
        quickActionTarget = null
        appState.openPlayer(target, playlist = feed.playlist)
      },
      onTogglePin = {
        appState.togglePinnedFollowedStreamer(target)
        quickActionTarget = null
      },
      onMoveToTop = {
        appState.moveFollowedStreamerToTop(target)
        quickActionTarget = null
      },
      onUnfollow = {
        appState.toggleFollow(target)
        quickActionTarget = null
      },
    )
  }
}

@Composable
private fun SectionGroupHeader(
  title: String,
  count: Int,
  isLiveSection: Boolean,
) {
  SectionLabel(
    title = title,
    count = count,
    dotColor = if (isLiveSection) MaterialTheme.catTv.live else MaterialTheme.catTv.textTertiary,
  )
}

@Composable
private fun StreamerQuickActionDialog(
  streamer: Streamer,
  isPinned: Boolean,
  onDismiss: () -> Unit,
  onWatch: () -> Unit,
  onTogglePin: () -> Unit,
  onMoveToTop: () -> Unit,
  onUnfollow: () -> Unit,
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
        .widthIn(max = 440.dp)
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
            label = if (streamer.isLive) "进入直播间观看" else "查看直播间",
            icon = Icons.Default.PlayArrow,
            highlighted = streamer.isLive,
            onClick = onWatch,
            modifier = Modifier.focusRequester(firstFocusRequester),
          )
          CatTvMenuItem(
            label = if (isPinned) "取消顶部置顶" else "设为顶部置顶",
            icon = Icons.Default.PushPin,
            onClick = onTogglePin,
          )
          CatTvMenuItem(
            label = "排到关注列表最前",
            icon = Icons.Default.VerticalAlignTop,
            onClick = onMoveToTop,
          )
          CatTvMenuItem(
            label = "取消关注该主播",
            icon = Icons.Default.HeartBroken,
            danger = true,
            onClick = onUnfollow,
          )
        }
        KeyHint(text = "按返回键关闭", modifier = Modifier.align(Alignment.CenterHorizontally))
      }
    }
  }
}

@Composable
private fun PinnedAvatarItem(
  nickname: String,
  avatarUrl: String?,
  isLive: Boolean,
  isTv: Boolean,
  onClick: () -> Unit,
  onMenuAction: (() -> Unit)? = null,
  modifier: Modifier = Modifier,
) {
  val accent = MaterialTheme.catTv.live
  val bg = MaterialTheme.catTv.canvas
  val avatar = remember(avatarUrl) { normalizeHttpUrl(avatarUrl) }
  val itemWidth = if (isTv) 84.dp else 60.dp
  val avatarBoxSize = if (isTv) 66.dp else 56.dp

  Column(
    modifier = modifier
      .width(itemWidth)
      .tvFocusRing(RoundedCornerShape(18.dp), focusedScale = if (isTv) 1.08f else 1.0f)
      .tvMenuKeySupport(onMenuAction)
      .clip(RoundedCornerShape(18.dp))
      .clickable(onClick = onClick)
      .padding(vertical = 6.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(6.dp),
  ) {
    Box(modifier = Modifier.size(avatarBoxSize)) {
      Box(
        modifier = Modifier
          .matchParentSize()
          .border(width = 2.dp, color = if (isLive) accent else MaterialTheme.catTv.hairlineStrong, shape = CircleShape)
          .padding(3.dp)
          .clip(CircleShape)
          .background(bg),
      ) {
        if (avatar != null) {
          NetworkImage(url = avatar, contentDescription = null, modifier = Modifier.matchParentSize())
        } else {
          Box(modifier = Modifier.matchParentSize(), contentAlignment = Alignment.Center) {
            Text(text = nickname.take(1), style = MaterialTheme.typography.titleMedium)
          }
        }
      }

      if (isLive) {
        LiveBadge(
          modifier = Modifier
            .align(Alignment.BottomCenter)
            .offset(y = 6.dp),
        )
      }
    }

    Text(
      text = nickname,
      style = if (isTv) MaterialTheme.typography.labelMedium else MaterialTheme.typography.labelSmall,
      color = if (isLive) MaterialTheme.catTv.textPrimary else MaterialTheme.catTv.textSecondary,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
      modifier = Modifier.padding(top = if (isLive) 4.dp else 0.dp),
    )
  }
}

@Composable
private fun PinnedAddItem(
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val outline = MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)
  Column(
    modifier = modifier
      .width(60.dp)
      .tvFocusRing(RoundedCornerShape(18.dp))
      .clickable(onClick = onClick),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(6.dp),
  ) {
    Box(
      modifier = Modifier
        .size(56.dp)
        .clip(CircleShape)
        .drawWithCache {
          val strokeWidth = 1.5.dp.toPx()
          val radius = (size.minDimension - strokeWidth) / 2f
          val dashStroke = Stroke(
            width = strokeWidth,
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(10.dp.toPx(), 8.dp.toPx()), 0f),
          )
          onDrawBehind {
            drawCircle(
              color = outline,
              radius = radius,
              style = dashStroke,
            )
          }
        },
      contentAlignment = Alignment.Center,
    ) {
      Icon(
        imageVector = Icons.Default.Add,
        contentDescription = "添加置顶",
        tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f),
      )
    }
    Text(
      text = "添加",
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
      style = MaterialTheme.typography.labelSmall,
      color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f),
    )
  }
}

@Composable
private fun PinnedStreamerPickerDialog(
  items: List<Streamer>,
  initialSelectedKeys: List<String>,
  onDismiss: () -> Unit,
  onConfirm: (List<String>) -> Unit,
) {
  var selected by remember { mutableStateOf(initialSelectedKeys.toSet()) }
  val firstItemFocusRequester = remember { FocusRequester() }
  val confirmFocusRequester = remember { FocusRequester() }
  var dialogHasFocus by remember { mutableStateOf(false) }
  val firstItemKey = remember(items) {
    items.firstOrNull()?.let { "${it.platform.name}:${it.roomId}" }
  }

  val isEmpty = items.isEmpty()
  LaunchedEffect(isEmpty) {
    dialogHasFocus = false
  }

  TvDialogFocusEffect(
    key1 = isEmpty,
    primary = if (!isEmpty) firstItemFocusRequester else confirmFocusRequester,
    fallback = confirmFocusRequester,
    hasFocus = { dialogHasFocus },
  )

  Dialog(onDismissRequest = onDismiss) {
    CatTvDialogCard(
      modifier = Modifier
        .widthIn(max = 540.dp)
        .fillMaxWidth()
        .onFocusChanged { dialogHasFocus = it.hasFocus },
    ) {
      Column(
        modifier = Modifier.padding(22.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
      ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
          Text(
            text = "管理置顶主播",
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.catTv.textPrimary,
          )
          KeyHint(text = "置顶主播会以头像形式固定显示在关注页顶部 · 已选 ${selected.size} 位")
        }

        if (items.isEmpty()) {
          Text("暂无关注主播。", style = MaterialTheme.typography.bodyMedium)
        } else {
          LazyColumn(
            modifier = Modifier
              .fillMaxWidth()
              .heightIn(max = 360.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            lazyItems(items, key = { "${it.platform.name}:${it.roomId}" }) { streamer ->
              val key = "${streamer.platform.name}:${streamer.roomId}"
              val checked = selected.contains(key)
              Row(
                modifier = Modifier
                  .fillMaxWidth()
                  .then(
                    if (key == firstItemKey) {
                      Modifier
                        .focusRequester(firstItemFocusRequester)
                        .onFocusChanged { if (it.hasFocus) dialogHasFocus = true }
                    } else {
                      Modifier
                    },
                  )
                  .tvFocusRing(RoundedCornerShape(14.dp), focusedScale = 1.02f)
                  .clip(RoundedCornerShape(14.dp))
                  .background(
                    if (checked) MaterialTheme.catTv.accentSoft
                    else MaterialTheme.catTv.surfaceMuted,
                  )
                  .clickable {
                    selected = if (checked) selected - key else selected + key
                  }
                  .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
              ) {
                Icon(
                  imageVector = if (checked) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked,
                  contentDescription = null,
                  tint = if (checked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                )
                val avatar = normalizeHttpUrl(streamer.avatarUrl)
                Box(
                  modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                  contentAlignment = Alignment.Center,
                ) {
                  if (avatar != null) {
                    NetworkImage(url = avatar, contentDescription = streamer.name, modifier = Modifier.fillMaxSize())
                  } else {
                    Text(text = streamer.name.take(1), style = MaterialTheme.typography.titleMedium)
                  }
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                  Text(
                    text = streamer.name,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
                  )
                  Text(
                    text = "${streamer.platform.title} · ${if (streamer.isLive) "直播中" else "未开播"}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                  )
                }
              }
            }
          }
        }

        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.End,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          CategoryPill(
            label = "取消",
            selected = false,
            onClick = onDismiss,
          )
          Spacer(modifier = Modifier.width(10.dp))
          CategoryPill(
            label = "保存置顶",
            selected = true,
            onClick = { onConfirm(selected.toList()) },
            modifier = Modifier
              .focusRequester(confirmFocusRequester)
              .onFocusChanged { if (it.hasFocus) dialogHasFocus = true },
          )
        }
      }
    }
  }
}
