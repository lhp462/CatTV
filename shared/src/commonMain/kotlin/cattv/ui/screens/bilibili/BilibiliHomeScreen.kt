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

  val gridState = rememberLazyGridState(
    initialFirstVisibleItemIndex = initialSnap?.firstVisibleIndex ?: 0,
    initialFirstVisibleItemScrollOffset = initialSnap?.firstVisibleOffset ?: 0,
  )
  val scope = rememberCoroutineScope()

  DisposableEffect(Unit) {
    onDispose {
      appState.updateCatalogScrollPosition(
        cacheKey = BILIBILI_CACHE_KEY,
        firstVisibleIndex = gridState.firstVisibleItemIndex,
        firstVisibleOffset = gridState.firstVisibleItemScrollOffset,
      )
    }
  }

  suspend fun loadPage(reset: Boolean) {
    val cate2 = selectedCate2 ?: run {
      if (reset) appState.platformSwitchLoading = false
      return
    }
    if (reset) {
      rooms = emptyList()
      hasMore = true
      page = 1
    }
    if (!hasMore) return
    if (reset) loading = true else loadingMore = true
    try {
      val resp: PagedResult<Streamer> = appState.repo.fetchBilibiliLiveList(
        parentAreaId = cate2.parentAreaId,
        areaId = cate2.areaId,
        page = page,
        pageSize = PAGE_SIZE,
      )
      val incoming = resp.items
      val old = rooms
      val (merged, addedCount) = if (reset) {
        incoming to incoming.size
      } else {
        val existing = old.asSequence().map { it.roomId }.toHashSet()
        val added = incoming.filter { existing.add(it.roomId) }
        (old + added) to added.size
      }
      rooms = merged
      hasMore = incoming.isNotEmpty() && addedCount > 0
      page += 1
      appState.saveCatalogSnapshot(
        cacheKey = BILIBILI_CACHE_KEY,
        snapshot = PlatformCatalogSnapshot(
          primaryKey = selectedCate1?.parentAreaId?.toString(),
          secondaryKey = "${cate2.parentAreaId}:${cate2.areaId}",
          rooms = merged,
          page = page,
          hasMore = hasMore,
          firstVisibleIndex = if (reset) 0 else gridState.firstVisibleItemIndex,
          firstVisibleOffset = if (reset) 0 else gridState.firstVisibleItemScrollOffset,
        ),
      )
    } finally {
      if (reset) loading = false else loadingMore = false
      if (reset) appState.platformSwitchLoading = false
    }
  }

  LaunchedEffect(Unit) {
    if (initialSnap == null) loading = true
    val data = runCatching { appState.repo.fetchBilibiliCategories() }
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
    loadPage(reset = true)
    gridState.scrollToItem(0)
  }

  LazyGridLoadMoreEffect(
    gridState = gridState,
    enabled = !loading && !loadingMore && hasMore,
    itemCount = rooms.size,
  ) {
    loadPage(reset = false)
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
      skipInitialFetch = false
      selectedCate1 = c1
      selectedCate2 = c1.cate2List.firstOrNull()
    },
    secondaryCategories = secondaryOptions,
    selectedSecondaryKey = selectedSecondaryKey,
    onSelectSecondary = { key ->
      val next = selectedCate1?.cate2List?.firstOrNull { "${it.parentAreaId}:${it.areaId}" == key } ?: return@PlatformCatalogView
      if (selectedSecondaryKey == key) return@PlatformCatalogView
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
      scope.launch {
        refreshing = true
        runCatching {
          loadPage(reset = true)
          gridState.scrollToItem(0)
        }
        refreshing = false
      }
    },
    gridState = gridState,
    showAuthAction = true,
    authLoggedIn = bilibiliLoggedIn,
    authPlatformLabel = "B站",
    onAuthClick = if (bilibiliLoggedIn) onLogoutBilibili else onOpenBilibiliLogin,
    modifier = modifier,
  )
}
