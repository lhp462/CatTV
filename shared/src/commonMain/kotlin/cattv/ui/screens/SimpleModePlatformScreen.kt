package cattv.ui.screens

import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import cattv.model.Platform
import cattv.model.Streamer
import cattv.repo.PagedResult
import cattv.state.AppState
import cattv.state.PlatformCatalogSnapshot
import cattv.state.SubscribedPartition
import cattv.ui.components.CatalogPillOption
import cattv.ui.components.LazyGridLoadMoreEffect
import cattv.ui.components.PlatformCatalogView
import cattv.util.suspendRunCatching
import kotlin.random.Random
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

private fun generateMsToken(length: Int = 107): String {
  val charset = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
  return buildString(length) {
    repeat(length) { append(charset[Random.nextInt(charset.length)]) }
  }
}

@Composable
fun SimpleModePlatformScreen(
  appState: AppState,
  partitions: List<SubscribedPartition>,
  modifier: Modifier = Modifier,
  bilibiliLoggedIn: Boolean = false,
  onOpenBilibiliLogin: () -> Unit = {},
  onLogoutBilibili: () -> Unit = {},
  douyuLoggedIn: Boolean = false,
  onOpenDouyuLogin: () -> Unit = {},
  onLogoutDouyu: () -> Unit = {},
) {
  val platform = partitions.firstOrNull()?.platform ?: appState.selectedPlatform
  val cacheKey = "simple:${platform.name}"
  val initialSnap = remember(cacheKey) { appState.getCatalogSnapshot(cacheKey) }
  val pageSize = if (platform == Platform.Douyin) 15 else 20

  val initialPartitionId = initialSnap?.primaryKey
    ?: appState.currentPartition?.takeIf { it.platform == platform }?.id
  var selectedPartition by remember(partitions) {
    val initial = partitions.firstOrNull { it.id == initialPartitionId } ?: partitions.first()
    mutableStateOf(initial)
  }

  val snapMatchesInitial = initialSnap != null && initialSnap.primaryKey == selectedPartition.id
  var rooms by remember(cacheKey) {
    mutableStateOf(if (snapMatchesInitial) initialSnap!!.rooms else emptyList())
  }
  var loading by remember(cacheKey) { mutableStateOf(!snapMatchesInitial) }
  var loadingMore by remember(cacheKey) { mutableStateOf(false) }
  var hasMore by remember(cacheKey) { mutableStateOf(if (snapMatchesInitial) initialSnap!!.hasMore else true) }
  var page by remember(cacheKey) { mutableIntStateOf(if (snapMatchesInitial) initialSnap!!.page else 0) }
  var offset by remember(cacheKey) { mutableIntStateOf(if (snapMatchesInitial) initialSnap!!.offset else 0) }
  var msToken by remember(cacheKey) { mutableStateOf(generateMsToken()) }
  var refreshing by remember(cacheKey) { mutableStateOf(false) }
  var skipInitialFetch by remember(cacheKey) { mutableStateOf(snapMatchesInitial) }

  var loadJob by remember(cacheKey) { mutableStateOf<Job?>(null) }
  var requestGen by remember(cacheKey) { mutableIntStateOf(0) }

  val gridState = rememberLazyGridState(
    initialFirstVisibleItemIndex = if (snapMatchesInitial) initialSnap!!.firstVisibleIndex else 0,
    initialFirstVisibleItemScrollOffset = if (snapMatchesInitial) initialSnap!!.firstVisibleOffset else 0,
  )
  val scope = rememberCoroutineScope()

  DisposableEffect(cacheKey) {
    onDispose {
      loadJob?.cancel()
      loadJob = null
      appState.updateCatalogScrollPosition(
        cacheKey = cacheKey,
        firstVisibleIndex = gridState.firstVisibleItemIndex,
        firstVisibleOffset = gridState.firstVisibleItemScrollOffset,
      )
    }
  }

  fun triggerLoadPage(
    reset: Boolean,
    scrollTopOnComplete: Boolean = false,
    isRefresh: Boolean = false,
  ): Job? {
    val partitionSnapshot = selectedPartition
    val key = partitionSnapshot.id
    if (key.isBlank()) {
      if (reset) {
        loading = false
        if (isRefresh) refreshing = false
        appState.platformSwitchLoading = false
      }
      return null
    }

    if (!reset && (loading || loadingMore || !hasMore || loadJob?.isActive == true)) {
      return null
    }

    val myGen = if (reset) {
      loadJob?.cancel()
      requestGen += 1
      rooms = emptyList()
      hasMore = true
      page = 0
      offset = 0
      msToken = generateMsToken()
      loading = true
      loadingMore = false
      if (isRefresh) refreshing = true
      requestGen
    } else {
      loadingMore = true
      requestGen
    }

    val fetchPage = page
    val fetchOffset = offset
    val fetchToken = msToken
    val job = scope.launch {
      try {
        val resp: PagedResult<Streamer> = suspendRunCatching {
          when (platform) {
            Platform.Douyu -> {
              val parts = key.split(':')
              val isCate3 = parts.getOrNull(1) == "c3"
              val id = parts.getOrNull(2).orEmpty()
              if (isCate3) {
                appState.repo.fetchDouyuLiveListByCate3(
                  cate3Id = id,
                  page = (fetchPage + 1).coerceAtLeast(1),
                  limit = pageSize,
                )
              } else {
                appState.repo.fetchDouyuLiveListByCate2(
                  cate2Id = id,
                  offset = fetchPage * pageSize,
                  limit = pageSize,
                )
              }
            }
            Platform.Huya -> {
              val gid = key.substringAfter("huya:", missingDelimiterValue = "")
              appState.repo.fetchHuyaLiveList(
                gid = gid,
                page = (fetchPage + 1).coerceAtLeast(1),
                limit = pageSize,
              )
            }
            Platform.Douyin -> {
              val parts = key.split(':')
              val partitionType = parts.getOrNull(1).orEmpty()
              val partition = parts.getOrNull(2).orEmpty()
              appState.repo.fetchDouyinPartitionLiveList(
                partition = partition,
                partitionType = partitionType,
                offset = fetchOffset,
                limit = pageSize,
                msToken = fetchToken,
              )
            }
            Platform.Bilibili -> {
              val parts = key.split(':')
              val parentAreaId = parts.getOrNull(1)?.toIntOrNull() ?: 0
              val areaId = parts.getOrNull(2)?.toIntOrNull() ?: 0
              appState.repo.fetchBilibiliLiveList(
                parentAreaId = parentAreaId,
                areaId = areaId,
                page = (fetchPage + 1).coerceAtLeast(1),
                pageSize = pageSize,
              )
            }
            else -> PagedResult(emptyList())
          }
        }.getOrElse { PagedResult(emptyList(), total = null) }

        ensureActive()
        if (myGen != requestGen) return@launch

        val incoming = resp.items
        val old = if (reset) emptyList() else rooms
        val (merged, addedCount) = if (reset) {
          val unique = incoming.distinctBy { it.roomId }
          unique to unique.size
        } else {
          val existing = old.asSequence().map { it.roomId }.toHashSet()
          val added = incoming.filter { existing.add(it.roomId) }
          (old + added) to added.size
        }
        rooms = merged
        hasMore = incoming.isNotEmpty() && addedCount > 0

        if (platform == Platform.Douyin) {
          offset = fetchOffset + incoming.size
        }
        page = fetchPage + 1
        appState.saveCatalogSnapshot(
          cacheKey = cacheKey,
          snapshot = PlatformCatalogSnapshot(
            primaryKey = partitionSnapshot.id,
            secondaryKey = null,
            rooms = merged,
            page = page,
            offset = offset,
            hasMore = hasMore,
            firstVisibleIndex = if (reset) 0 else gridState.firstVisibleItemIndex,
            firstVisibleOffset = if (reset) 0 else gridState.firstVisibleItemScrollOffset,
          ),
        )
        if (scrollTopOnComplete) {
          gridState.scrollToItem(0)
        }
      } finally {
        if (myGen == requestGen) {
          if (reset) loading = false else loadingMore = false
          if (isRefresh) refreshing = false
          if (reset) appState.platformSwitchLoading = false
        }
      }
    }
    loadJob = job
    return job
  }

  LaunchedEffect(selectedPartition.id) {
    appState.currentPartition = selectedPartition
    if (skipInitialFetch) {
      skipInitialFetch = false
      loading = false
      appState.platformSwitchLoading = false
      return@LaunchedEffect
    }
    triggerLoadPage(reset = true, scrollTopOnComplete = true)?.join()
  }

  LazyGridLoadMoreEffect(
    gridState = gridState,
    enabled = !loading && !loadingMore && hasMore && !appState.platformSwitchLoading,
    itemCount = rooms.size,
  ) {
    triggerLoadPage(reset = false)?.join()
  }

  val primaryOptions = remember(partitions) {
    partitions.map { CatalogPillOption(key = it.id, label = it.name) }
  }

  PlatformCatalogView(
    appState = appState,
    platformTitle = "${platform.title} · 常用分区",
    primaryCategories = primaryOptions,
    selectedPrimaryKey = selectedPartition.id,
    onSelectPrimary = { key ->
      val p = partitions.firstOrNull { it.id == key } ?: return@PlatformCatalogView
      if (selectedPartition.id == p.id) return@PlatformCatalogView
      loadJob?.cancel()
      requestGen += 1
      skipInitialFetch = false
      selectedPartition = p
      appState.currentPartition = p
    },
    secondaryCategories = emptyList(),
    selectedSecondaryKey = null,
    onSelectSecondary = {},
    currentPartition = selectedPartition,
    rooms = rooms,
    loading = loading,
    loadingMore = loadingMore,
    hasMore = hasMore,
    refreshing = refreshing,
    onRefresh = {
      if (refreshing || loading) return@PlatformCatalogView
      skipInitialFetch = false
      triggerLoadPage(reset = true, scrollTopOnComplete = true, isRefresh = true)
    },
    gridState = gridState,
    showAuthAction = platform == Platform.Bilibili || platform == Platform.Douyu,
    authLoggedIn = when (platform) {
      Platform.Bilibili -> bilibiliLoggedIn
      Platform.Douyu -> douyuLoggedIn
      else -> false
    },
    authPlatformLabel = if (platform == Platform.Douyu) "斗鱼" else "B站",
    onAuthClick = when (platform) {
      Platform.Bilibili -> if (bilibiliLoggedIn) onLogoutBilibili else onOpenBilibiliLogin
      Platform.Douyu -> if (douyuLoggedIn) onLogoutDouyu else onOpenDouyuLogin
      else -> ({})
    },
    modifier = modifier,
  )
}
