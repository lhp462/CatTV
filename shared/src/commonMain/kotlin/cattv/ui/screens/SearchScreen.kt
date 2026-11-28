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
import androidx.compose.foundation.lazy.grid.GridCells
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
import cattv.ui.components.BilibiliLoginDialog
import cattv.ui.components.CatalogStreamerQuickFollowDialog
import cattv.ui.components.CategoryPill
import cattv.ui.components.DouyuLoginDialog
import cattv.ui.components.ScreenHeader
import cattv.ui.components.StreamerCard
import cattv.ui.components.StreamerCardStyle
import cattv.ui.components.tvFocusRing
import cattv.ui.system.LocalIsTv
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun SearchScreen(
  appState: AppState,
  modifier: Modifier = Modifier,
) {
  val isTv = LocalIsTv
  val focusManager = LocalFocusManager.current
  var query by remember { mutableStateOf("") }
  var results by remember(appState.selectedPlatform) { mutableStateOf<List<Streamer>>(emptyList()) }
  var loading by remember(appState.selectedPlatform) { mutableStateOf(false) }
  var error by remember(appState.selectedPlatform) { mutableStateOf<String?>(null) }
  var directJumping by remember { mutableStateOf(false) }
  var quickFollowTarget by remember { mutableStateOf<Streamer?>(null) }

  val platform = appState.selectedPlatform
  val supported = platform == Platform.Douyu || platform == Platform.Huya || platform == Platform.Bilibili || platform == Platform.Douyin
  val scope = rememberCoroutineScope()

  var showBilibiliLoginDialog by remember { mutableStateOf(false) }
  var bilibiliLoggedIn by remember { mutableStateOf(false) }
  var showDouyuLoginDialog by remember { mutableStateOf(false) }
  var douyuLoggedIn by remember { mutableStateOf(false) }
  val searchInputFocusRequester = remember { FocusRequester() }
  val restoreFocusRequester = remember { FocusRequester() }

  val placeholder = when (platform) {
    Platform.Huya -> "搜索虎牙主播或输入纯数字房间号…"
    Platform.Bilibili -> "搜索哔哩哔哩直播间或输入房间号…"
    Platform.Douyin -> "输入抖音房间号（webRid）…"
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
      val seed = Streamer(
        platform = platform,
        roomId = roomId,
        name = "${platform.title}主播",
        title = "房间 $roomId",
        viewerText = "",
        isLive = true,
      )
      val enriched = runCatching { appState.repo.fetchFollowedStreamerSnapshot(seed) }
        .getOrNull()
        ?.copy(platform = platform, roomId = roomId)
        ?: seed
      directJumping = false
      appState.openPlayer(enriched, playlist = results.ifEmpty { listOf(enriched) })
    }
  }

  LaunchedEffect(platform, trimmedQuery) {
    error = null
    if (!supported || trimmedQuery.isEmpty()) {
      results = emptyList()
      loading = false
      return@LaunchedEffect
    }

    loading = true
    delay(280)
    runCatching { appState.repo.searchAnchors(platform = platform, keyword = trimmedQuery) }
      .onSuccess {
        results = it
        if (it.isNotEmpty() && trimmedQuery.length >= 2) {
          appState.addSearchHistory(trimmedQuery)
        }
      }
      .onFailure {
        results = emptyList()
        error = it.message ?: "搜索失败"
      }
    loading = false
  }

  LaunchedEffect(platform) {
    bilibiliLoggedIn = if (platform == Platform.Bilibili) {
      !runCatching { appState.repo.getBilibiliCookie() }.getOrNull().isNullOrBlank()
    } else {
      showBilibiliLoginDialog = false
      false
    }
    douyuLoggedIn = if (platform == Platform.Douyu) {
      !runCatching { appState.repo.getDouyuCookie() }.getOrNull().isNullOrBlank()
    } else {
      showDouyuLoginDialog = false
      false
    }
  }

  if (platform == Platform.Bilibili && showBilibiliLoginDialog) {
    BilibiliLoginDialog(
      repo = appState.repo,
      onDismissRequest = { showBilibiliLoginDialog = false },
      onLoginSuccess = {
        scope.launch {
          bilibiliLoggedIn = !runCatching { appState.repo.getBilibiliCookie() }.getOrNull().isNullOrBlank()
        }
      },
    )
  }

  if (platform == Platform.Douyu && showDouyuLoginDialog) {
    DouyuLoginDialog(
      repo = appState.repo,
      onDismissRequest = { showDouyuLoginDialog = false },
      onLoginSuccess = {
        scope.launch {
          douyuLoggedIn = !runCatching { appState.repo.getDouyuCookie() }.getOrNull().isNullOrBlank()
        }
      },
    )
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
  LaunchedEffect(isTv, loading, restoreIdx) {
    if (!isTv) return@LaunchedEffect
    if (!loading && restoreIdx >= 0) {
      withFrameNanos { }
      delay(35)
      runCatching { restoreFocusRequester.requestFocus() }
    }
  }

  // When arriving on SearchScreen on TV, focus the search input cleanly (avoiding bottom-left rail -> bottom empty space jump).
  LaunchedEffect(isTv) {
    if (!isTv) return@LaunchedEffect
    if (restoreIdx >= 0) return@LaunchedEffect
    withFrameNanos { }
    delay(40)
    runCatching { searchInputFocusRequester.requestFocus() }
  }

  val platforms = remember { Platform.entries.filter { it != Platform.Custom } }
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
        subtitle = "输入主播名搜索，或直接输入房间号一键直达",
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
        onValueChange = { query = it },
        placeholder = { Text(placeholder) },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(
          onSearch = {
            if (trimmedQuery.isNotEmpty()) {
              appState.addSearchHistory(trimmedQuery)
            }
            focusManager.clearFocus(force = false)
          },
        ),
        trailingIcon = {
          if (!isTv) {
            Row(verticalAlignment = Alignment.CenterVertically) {
              if (query.isNotEmpty()) {
                IconButton(onClick = { query = "" }) {
                  Icon(Icons.Default.Clear, contentDescription = "清空")
                }
              }
              if (platform == Platform.Bilibili) {
                IconButton(
                  onClick = {
                    if (bilibiliLoggedIn) {
                      scope.launch {
                        appState.repo.clearBilibiliCookie()
                        bilibiliLoggedIn = false
                      }
                    } else {
                      showBilibiliLoginDialog = true
                    }
                  },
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
                  onClick = {
                    if (douyuLoggedIn) {
                      scope.launch {
                        appState.repo.clearDouyuCookie()
                        douyuLoggedIn = false
                      }
                    } else {
                      showDouyuLoginDialog = true
                    }
                  },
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
            onClick = { query = "" },
          )
        }
        if (platform == Platform.Bilibili) {
          CategoryPill(
            label = if (bilibiliLoggedIn) "B站已登录" else "B站扫码登录",
            selected = !bilibiliLoggedIn,
            onClick = {
              if (bilibiliLoggedIn) {
                scope.launch {
                  appState.repo.clearBilibiliCookie()
                  bilibiliLoggedIn = false
                }
              } else {
                showBilibiliLoginDialog = true
              }
            },
          )
        } else if (platform == Platform.Douyu) {
          CategoryPill(
            label = if (douyuLoggedIn) "斗鱼已登录" else "斗鱼扫码登录",
            selected = !douyuLoggedIn,
            onClick = {
              if (douyuLoggedIn) {
                scope.launch {
                  appState.repo.clearDouyuCookie()
                  douyuLoggedIn = false
                }
              } else {
                showDouyuLoginDialog = true
              }
            },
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
              onClick = appState::clearSearchHistory,
            )
          } else {
            TextButton(onClick = appState::clearSearchHistory) {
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
              onClick = { query = keyword },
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
        Text(
          text = msg,
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.error,
        )
      }

      if (!loading && error == null && trimmedQuery.isNotEmpty() && results.isEmpty() && !isPureRoomDigits) {
        Box(
          modifier = Modifier.fillMaxWidth().padding(vertical = 36.dp),
          contentAlignment = Alignment.Center,
        ) {
          Text(
            text = "没有找到相关直播间",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.72f),
          )
        }
      }

      val followedSet = appState.followedKeySet
      if (isTv) {
        LazyVerticalGrid(
          modifier = Modifier.fillMaxSize(),
          columns = GridCells.Adaptive(240.dp),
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
              modifier = if (index == restoreIdx) Modifier.focusRequester(restoreFocusRequester) else Modifier,
            )
          }
        }
      } else {
        LazyColumn(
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
