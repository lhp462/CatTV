package cattv.ui.screens.bilibili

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
import cattv.repo.BilibiliCate1
import cattv.repo.BilibiliCate2
import cattv.repo.PagedResult
import cattv.state.AppState
import cattv.state.PlatformCatalogSnapshot
import cattv.state.SubscribedPartition
import cattv.ui.components.CatalogPillOption
import cattv.ui.components.LazyGridLoadMoreEffect
import cattv.ui.components.PlatformCatalogView
import cattv.util.suspendRunCatching
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

private const val PAGE_SIZE = 20
private const val BILIBILI_CACHE_KEY = "catalog:Bilibili"

@Composable
fun BilibiliHomeScreen(
  appState: AppState,
  modifier: Modifier = Modifier,
  bilibiliLoggedIn: Boolean = false,
  onOpenBilibiliLogin: () -> Unit = {},
  onLogoutBilibili: () -> Unit = {},
) {
  val initialSnap = remember { appState.getCatalogSnapshot(BILIBILI_CACHE_KEY) }

  var categories: List<BilibiliCate1> by remember { mutableStateOf(emptyList()) }
  var selectedCate1: BilibiliCate1? by remember { mutableStateOf(null) }
  var selectedCate2: BilibiliCate2? by remember { mutableStateOf(null) }

  var rooms by remember { mutableStateOf<List<Streamer>>(initialSnap?.rooms.orEmpty()) }
  var loading by remember { mutableStateOf(initialSnap == null) }
  var loadingMore by remember { mutableStateOf(false) }
  var hasMore by remember { mutableStateOf(initialSnap?.hasMore ?: true) }
  var page by remember { mutableIntStateOf(initialSnap?.page ?: 1) }
  var refreshing by remember { mutableStateOf(false) }
  var skipInitialFetch by remember { mutableStateOf(initialSnap != null) }

  var loadJob by remember { mutableStateOf<Job?>(null) }
  var requestGen by remember { mutableIntStateOf(0) }

  val gridState = rememberLazyGridState(
    initialFirstVisibleItemIndex = initialSnap?.firstVisibleIndex ?: 0,
    initialFirstVisibleItemScrollOffset = initialSnap?.firstVisibleOffset ?: 0,
  )
  val scope = rememberCoroutineScope()

  DisposableEffect(Unit) {
    onDispose {
      loadJob?.cancel()
      loadJob = null
      appState.updateCatalogScrollPosition(
        cacheKey = BILIBILI_CACHE_KEY,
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
    val cate1 = selectedCate1
    val cate2 = selectedCate2 ?: run {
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
      page = 1
      loading = true
      loadingMore = false
      if (isRefresh) refreshing = true
      requestGen
    } else {
      loadingMore = true
      requestGen
    }

    val fetchPage = page
    val job = scope.launch {
      try {
        val resp: PagedResult<Streamer> = suspendRunCatching {
          appState.repo.fetchBilibiliLiveList(
            parentAreaId = cate2.parentAreaId,
            areaId = cate2.areaId,
            page = fetchPage,
            pageSize = PAGE_SIZE,
          )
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
        page = fetchPage + 1
        appState.saveCatalogSnapshot(
          cacheKey = BILIBILI_CACHE_KEY,
          snapshot = PlatformCatalogSnapshot(
            primaryKey = cate1?.parentAreaId?.toString(),
            secondaryKey = "${cate2.parentAreaId}:${cate2.areaId}",
            rooms = merged,
            page = page,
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

  LaunchedEffect(Unit) {
    if (initialSnap == null) loading = true
    val data = suspendRunCatching { appState.repo.fetchBilibiliCategories() }
      .onFailure {
        loading = false
        appState.platformSwitchLoading = false
      }
      .getOrNull() ?: return@LaunchedEffect
    categories = data

    if (initialSnap != null) {
      val pId = initialSnap.primaryKey?.toIntOrNull()
      val c1 = data.firstOrNull { it.parentAreaId == pId } ?: data.firstOrNull()
      val c2 = c1?.cate2List?.firstOrNull { "${it.parentAreaId}:${it.areaId}" == initialSnap.secondaryKey }
        ?: c1?.cate2List?.firstOrNull()
      selectedCate1 = c1
      selectedCate2 = c2
      loading = false
      appState.platformSwitchLoading = false
      return@LaunchedEffect
    }

    val savedParts = appState.currentPartition
      ?.takeIf { it.platform == Platform.Bilibili }
      ?.id
      ?.split(':')
      .orEmpty()
    val savedParentAreaId = savedParts.getOrNull(1)?.toIntOrNull()
    val savedAreaId = savedParts.getOrNull(2)?.toIntOrNull()

    val saved = if (savedParentAreaId != null && savedAreaId != null) {
      data.asSequence().mapNotNull { c1 ->
        val c2 = c1.cate2List.firstOrNull { it.parentAreaId == savedParentAreaId && it.areaId == savedAreaId }
        c2?.let { c1 to it }
      }.firstOrNull()
    } else {
      null
    }

    selectedCate1 = saved?.first ?: data.firstOrNull()
    selectedCate2 = saved?.second ?: selectedCate1?.cate2List?.firstOrNull()
    if (selectedCate2 == null) {
      loading = false
      appState.platformSwitchLoading = false
    }
  }

  LaunchedEffect(selectedCate2?.parentAreaId, selectedCate2?.areaId) {
    val cate2 = selectedCate2 ?: return@LaunchedEffect
    appState.currentPartition = SubscribedPartition(
      id = "bilibili:${cate2.parentAreaId}:${cate2.areaId}",
      name = cate2.name,
      platform = Platform.Bilibili,
    )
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
    enabled = !loading && !loadingMore && hasMore,
    itemCount = rooms.size,
  ) {
    triggerLoadPage(reset = false)?.join()
  }

  val currentPartition: SubscribedPartition? = selectedCate2?.let {
    SubscribedPartition(
      id = "bilibili:${it.parentAreaId}:${it.areaId}",
      name = it.name,
      platform = Platform.Bilibili,
    )
  }

  val primaryOptions = remember(categories) {
    categories.map { CatalogPillOption(key = it.parentAreaId.toString(), label = it.name) }
  }
  val secondaryOptions = remember(selectedCate1) {
    selectedCate1?.cate2List.orEmpty().map {
      CatalogPillOption(key = "${it.parentAreaId}:${it.areaId}", label = it.name)
    }
  }
  val selectedSecondaryKey = selectedCate2?.let { "${it.parentAreaId}:${it.areaId}" }

  PlatformCatalogView(
    appState = appState,
    platformTitle = Platform.Bilibili.title,
    primaryCategories = primaryOptions,
    selectedPrimaryKey = selectedCate1?.parentAreaId?.toString(),
    onSelectPrimary = { key ->
      val parentId = key.toIntOrNull() ?: return@PlatformCatalogView
      val c1 = categories.firstOrNull { it.parentAreaId == parentId } ?: return@PlatformCatalogView
      if (selectedCate1?.parentAreaId == c1.parentAreaId) return@PlatformCatalogView
      loadJob?.cancel()
      requestGen += 1
      skipInitialFetch = false
      selectedCate1 = c1
      selectedCate2 = c1.cate2List.firstOrNull()
    },
    secondaryCategories = secondaryOptions,
    selectedSecondaryKey = selectedSecondaryKey,
    onSelectSecondary = { key ->
      val next = selectedCate1?.cate2List?.firstOrNull { "${it.parentAreaId}:${it.areaId}" == key } ?: return@PlatformCatalogView
      if (selectedSecondaryKey == key) return@PlatformCatalogView
      loadJob?.cancel()
      requestGen += 1
      skipInitialFetch = false
      selectedCate2 = next
    },
    currentPartition = currentPartition,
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
    showAuthAction = true,
    authLoggedIn = bilibiliLoggedIn,
    authPlatformLabel = "B站",
    onAuthClick = if (bilibiliLoggedIn) onLogoutBilibili else onOpenBilibiliLogin,
    modifier = modifier,
  )
}
