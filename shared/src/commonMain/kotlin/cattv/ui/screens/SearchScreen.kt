package cattv.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import cattv.ui.components.rememberRoomFocus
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
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import cattv.model.Platform
import cattv.model.Streamer
import cattv.state.AppState
import cattv.ui.components.CatalogStreamerQuickFollowDialog
import cattv.ui.components.CategoryPill
import cattv.ui.components.ScreenHeader
import cattv.ui.components.StreamerCard
import cattv.ui.components.StreamerCardStyle
import cattv.ui.components.tvFocusRing
import cattv.ui.system.LocalIsTv
import cattv.util.suspendRunCatching
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@Composable
fun SearchScreen(
  appState: AppState,
  modifier: Modifier = Modifier,
  bilibiliLoggedIn: Boolean = appState.bilibiliLoggedIn,
  onOpenBilibiliLogin: () -> Unit = {},
  onLogoutBilibili: () -> Unit = {},
  douyuLoggedIn: Boolean = appState.douyuLoggedIn,
  onOpenDouyuLogin: () -> Unit = {},
  onLogoutDouyu: () -> Unit = {},
) {
  val isTv = LocalIsTv
  val focusManager = LocalFocusManager.current
  var query by remember { mutableStateOf(appState.lastSearchQuery) }
  val platform = appState.selectedPlatform
  var attempt by remember(platform, query.trim()) { mutableStateOf(0) }
  val cache = remember(platform, query, attempt) { if (attempt == 0) appState.cachedSearch(platform, query.trim()) else null }
  var results by remember(platform, query.trim()) { mutableStateOf(cache.orEmpty()) }
  val scrollKey = "search:$platform:${query.trim()}"
  val saved = remember(scrollKey) { if (cache != null) appState.getScrollPosition(scrollKey) else 0 to 0 }
  val grid = remember(scrollKey) { androidx.compose.foundation.lazy.grid.LazyGridState(saved.first, saved.second) }
  val list = remember(scrollKey) { androidx.compose.foundation.lazy.LazyListState(saved.first, saved.second) }
  DisposableEffect(scrollKey, isTv) {
    onDispose {
      if (isTv) appState.updateCatalogScrollPosition(scrollKey, grid.firstVisibleItemIndex, grid.firstVisibleItemScrollOffset)
      else appState.updateCatalogScrollPosition(scrollKey, list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset)
    }
  }
  var loading by remember(platform, query.trim()) { mutableStateOf(platform != Platform.Douyin && cache == null && query.isNotBlank()) }
  var error by remember(appState.selectedPlatform) { mutableStateOf<String?>(null) }
  var directJumping by remember { mutableStateOf(false) }
  var quickFollowTarget by remember { mutableStateOf<Streamer?>(null) }

  val supported = platform == Platform.Douyu || platform == Platform.Huya || platform == Platform.Bilibili || platform == Platform.Douyin
  val scope = rememberCoroutineScope()

  val searchInputFocusRequester = remember { FocusRequester() }

  val placeholder = when (platform) {
    Platform.Huya -> "搜索虎牙主播或输入纯数字房间号…"
    Platform.Bilibili -> "搜索哔哩哔哩直播间或输入房间号…"
    Platform.Douyin -> "输入数字房间号，确认进入…"
    Platform.Custom -> "自定义分区暂不支持搜索"
    else -> "搜索斗鱼主播或输入纯数字房间号…"
  }

  val trimmedQuery = query.trim()
  val isPureRoomDigits = supported && trimmedQuery.length in 1..19 && trimmedQuery.all { it.isDigit() }

  fun jumpDirectlyToRoomId(roomId: String) {
    if (directJumping) return
    appState.addSearchHistory(roomId)
    focusManager.clearFocus(force = false)
    scope.launch {
      directJumping = true
      try {
        val seed = Streamer(
          platform = platform,
          roomId = roomId,
          name = "${platform.title}主播",
          title = "房间 $roomId",
          viewerText = "",
          isLive = true,
        )
        val enriched = suspendRunCatching { appState.repo.fetchFollowedStreamerSnapshot(seed) }
          .getOrNull()
          ?.copy(platform = platform, roomId = roomId)
          ?: seed
        ensureActive()
        if (platform != appState.selectedPlatform || roomId != query.trim()) return@launch
        appState.openPlayer(enriched, playlist = results.ifEmpty { listOf(enriched) })
      } finally {
        directJumping = false
      }
    }
  }

  LaunchedEffect(platform, trimmedQuery, attempt) {
    if (cache != null) {
      loading = false
      error = null
      return@LaunchedEffect
    }
    error = null
    if (!supported || trimmedQuery.isEmpty() || platform == Platform.Douyin) {
      results = emptyList()
      loading = false
      return@LaunchedEffect
    }

    loading = true
    try {
      delay(280)
      suspendRunCatching { appState.repo.searchAnchors(platform = platform, keyword = trimmedQuery) }
        .onSuccess { list ->
          ensureActive()
          val unique = list.distinctBy { appState.streamerKey(it) }
          results = unique
          if (unique.isNotEmpty()) appState.cacheSearch(platform, trimmedQuery, unique)
        }
        .onFailure {
          ensureActive()
          results = emptyList()
          error = "搜索失败，请检查网络"
        }
    } finally {
      if (coroutineContext.isActive) {
        loading = false
      }
    }
  }

  quickFollowTarget?.let { target ->
    CatalogStreamerQuickFollowDialog(
      streamer = target,
      followed = appState.isFollowed(target),
      onDismiss = { quickFollowTarget = null },
      onWatch = {
        quickFollowTarget = null
        appState.addSearchHistory(trimmedQuery)
        appState.openPlayer(target, playlist = results)
      },
      onToggleFollow = {
        appState.toggleFollow(target)
        quickFollowTarget = null
      },
    )
  }

  val targetRestoreKey = appState.lastFocusedStreamerKey
  val restoreIdx = remember(results, targetRestoreKey) {
    if (targetRestoreKey == null) -1
    else results.indexOfFirst { appState.streamerKey(it) == targetRestoreKey }
  }
  val focusTarget = rememberRoomFocus(appState, grid, restoreIdx,
    !loading, searchInputFocusRequester)

  // When arriving on SearchScreen on TV, focus the search input cleanly (avoiding bottom-left rail -> bottom empty space jump).
  LaunchedEffect(isTv) {
    if (!isTv) return@LaunchedEffect
    if (targetRestoreKey != null) return@LaunchedEffect
    withFrameNanos { }
    delay(40)
    runCatching { searchInputFocusRequester.requestFocus() }
  }

  val platforms = remember { Platform.entries.filter { it != Platform.Custom } }
  var confirmClear by remember { mutableStateOf(false) }
  if (confirmClear) {
    androidx.compose.material3.AlertDialog(
      onDismissRequest = { confirmClear = false },
      title = { Text("清空本机搜索记录？") },
      dismissButton = { CategoryPill("取消", false, { confirmClear = false }) },
      confirmButton = { CategoryPill("确认清空", true, {
        appState.clearSearchHistory()
        confirmClear = false
      }) },
    )
  }
  val historyItems = appState.searchHistory.toList()

  Column(
    modifier = modifier
      .fillMaxSize()
      .padding(
        horizontal = if (isTv) 30.dp else 14.dp,
        vertical = if (isTv) 26.dp else 8.dp,
      ),
    verticalArrangement = Arrangement.spacedBy(if (isTv) 14.dp else 10.dp),
  ) {
    if (isTv) {
      ScreenHeader(
        title = "搜索直播",
        subtitle = if (platform == Platform.Douyin) "输入抖音房间号直达直播间" else "输入主播名搜索，或输入房间号直达",
        brandColor = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(bottom = 6.dp),
        trailing = {
          platforms.forEach { p ->
            CategoryPill(
              label = p.title,
              selected = p == platform,
              compact = true,
              onClick = { appState.selectPlatform(p) },
            )
          }
        },
      )
    } else {
      LazyRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth(),
      ) {
        items(platforms, key = { it.name }) { p ->
          CategoryPill(
            label = p.title,
            selected = p == platform,
            onClick = { appState.selectPlatform(p) },
          )
        }
      }
    }

    Row(
      modifier = Modifier.fillMaxWidth(),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      OutlinedTextField(
        value = query,
        onValueChange = {
          query = it
          appState.lastSearchQuery = it
        },
        placeholder = { Text(placeholder) },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(
          onSearch = {
            if (platform == Platform.Douyin) {
              if (isPureRoomDigits) jumpDirectlyToRoomId(trimmedQuery)
            } else if (trimmedQuery.isNotEmpty()) {
              appState.addSearchHistory(trimmedQuery)
            }
            focusManager.clearFocus(force = false)
          },
        ),
        trailingIcon = {
          if (!isTv) {
            Row(verticalAlignment = Alignment.CenterVertically) {
              if (query.isNotEmpty()) {
                IconButton(onClick = { query = ""; appState.lastSearchQuery = "" }) {
                  Icon(Icons.Default.Clear, contentDescription = "清空")
                }
              }
              if (platform == Platform.Bilibili) {
                IconButton(
                  onClick = if (bilibiliLoggedIn) onLogoutBilibili else onOpenBilibiliLogin,
                ) {
                  Icon(
                    imageVector = if (bilibiliLoggedIn) Icons.AutoMirrored.Filled.Logout else Icons.Default.AccountCircle,
                    contentDescription = if (bilibiliLoggedIn) "退出登录" else "登录",
                    tint = if (bilibiliLoggedIn) {
                      MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
                    } else {
                      MaterialTheme.colorScheme.primary
                    },
                  )
                }
              } else if (platform == Platform.Douyu) {
                IconButton(
                  onClick = if (douyuLoggedIn) onLogoutDouyu else onOpenDouyuLogin,
                ) {
                  Icon(
                    imageVector = if (douyuLoggedIn) Icons.AutoMirrored.Filled.Logout else Icons.Default.AccountCircle,
                    contentDescription = if (douyuLoggedIn) "退出登录" else "登录",
                    tint = if (douyuLoggedIn) {
                      MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
                    } else {
                      MaterialTheme.colorScheme.primary
                    },
                  )
                }
              }
            }
          }
        },
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
          .weight(1f)
          .focusRequester(searchInputFocusRequester)
          .tvFocusRing(RoundedCornerShape(14.dp), focusedScale = 1.0f, matchChildFocus = true),
        singleLine = true,
      )

      if (isTv) {
        if (query.isNotEmpty()) {
          CategoryPill(
            label = "清空",
            selected = false,
            onClick = { query = ""; appState.lastSearchQuery = "" },
          )
        }
        if (platform == Platform.Bilibili) {
          CategoryPill(
            label = if (bilibiliLoggedIn) "B站已登录" else "B站扫码登录",
            selected = !bilibiliLoggedIn,
            onClick = if (bilibiliLoggedIn) onLogoutBilibili else onOpenBilibiliLogin,
          )
        } else if (platform == Platform.Douyu) {
          CategoryPill(
            label = if (douyuLoggedIn) "斗鱼已登录" else "斗鱼扫码登录",
            selected = !douyuLoggedIn,
            onClick = if (douyuLoggedIn) onLogoutDouyu else onOpenDouyuLogin,
          )
        }
      }
    }

    // Recent Search History when input is empty
    if (trimmedQuery.isEmpty() && historyItems.isNotEmpty()) {
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Text(
            text = "最近搜索",
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f),
          )
          if (isTv) {
            CategoryPill(
              label = "清空历史",
              selected = false,
              onClick = { confirmClear = true },
            )
          } else {
            TextButton(onClick = { confirmClear = true }) {
              Text("清空历史")
            }
          }
        }

        LazyRow(
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          modifier = Modifier.fillMaxWidth(),
        ) {
          items(historyItems, key = { "hist_$it" }) { keyword ->
            CategoryPill(
              label = keyword,
              selected = false,
              onClick = {
                query = keyword
                appState.lastSearchQuery = keyword
              },
            )
          }
        }
      }
    }

    if (!supported) {
      Text(
        text = placeholder,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f),
      )
    } else {
      if (isPureRoomDigits) {
        DirectRoomJumpCard(
          platformTitle = platform.title,
          roomId = trimmedQuery,
          busy = directJumping,
          onClick = { jumpDirectlyToRoomId(trimmedQuery) },
        )
      }

      if (loading) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(10.dp),
          modifier = Modifier.padding(top = 2.dp),
        ) {
          CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.5.dp)
          Text("正在搜索…", style = MaterialTheme.typography.bodyMedium)
        }
      }

      error?.let { msg ->
        CategoryPill("$msg · 重试", false, { attempt++ })
      }

      if (!loading && error == null && trimmedQuery.isNotEmpty() && results.isEmpty() && !isPureRoomDigits) {
        Box(
          modifier = Modifier.fillMaxWidth().padding(vertical = 36.dp),
          contentAlignment = Alignment.Center,
        ) {
          Text(
            text = if (platform == Platform.Douyin) "请输入 1 至 19 位数字房间号，再按确认进入" else "没有找到相关直播间",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f),
          )
        }
      }

      val followedSet = appState.followedKeySet
      if (isTv) {
        LazyVerticalGrid(
          modifier = Modifier.fillMaxSize(),
          state = grid,
          columns = appState.preferences.grid(true),
          contentPadding = PaddingValues(start = 6.dp, end = 6.dp, top = 6.dp, bottom = 28.dp),
          horizontalArrangement = Arrangement.spacedBy(18.dp),
          verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
          itemsIndexed(results, key = { _, it -> "${it.platform}-${it.roomId}" }, span = { _, _ -> GridItemSpan(1) }) { index, s ->
            StreamerCard(
              streamer = s,
              followed = followedSet.contains(appState.streamerKey(s)),
              onClick = {
                appState.addSearchHistory(trimmedQuery)
                appState.openPlayer(s, playlist = results)
              },
              onToggleFollow = { appState.toggleFollow(s) },
              onMenuAction = { quickFollowTarget = s },
              style = StreamerCardStyle.Search,
              modifier = if (index == restoreIdx) focusTarget.modifier else Modifier,
            )
          }
        }
      } else {
        LazyColumn(
          state = list,
          modifier = Modifier.fillMaxSize(),
          contentPadding = PaddingValues(bottom = 12.dp),
          verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          items(results, key = { "${it.platform}-${it.roomId}" }) { s ->
            StreamerCard(
              streamer = s,
              followed = followedSet.contains(appState.streamerKey(s)),
              onClick = {
                appState.addSearchHistory(trimmedQuery)
                appState.openPlayer(s, playlist = results)
              },
              onToggleFollow = { appState.toggleFollow(s) },
              style = StreamerCardStyle.Search,
            )
          }
        }
      }
    }
  }
}

@Composable
private fun DirectRoomJumpCard(
  platformTitle: String,
  roomId: String,
  busy: Boolean,
  onClick: () -> Unit,
) {
  val shape = RoundedCornerShape(14.dp)
  Surface(
    modifier = Modifier
      .fillMaxWidth()
      .tvFocusRing(shape, focusedScale = 1.02f)
      .clip(shape)
      .clickable(enabled = !busy, onClick = onClick),
    shape = shape,
    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
    tonalElevation = 0.dp,
    shadowElevation = 0.dp,
  ) {
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 16.dp, vertical = 11.dp),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
          text = if (busy) "正在打开房间 $roomId…" else "直达 $platformTitle 房间号：$roomId",
          style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Black),
          color = MaterialTheme.colorScheme.primary,
        )
        Text(
          text = "即使搜索接口未收录短号或冷门房间，也可直接进入该房间播放",
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
        )
      }
      Icon(
        imageVector = Icons.AutoMirrored.Filled.ArrowForward,
        contentDescription = "进入房间",
        tint = MaterialTheme.colorScheme.primary,
      )
    }
  }
}
