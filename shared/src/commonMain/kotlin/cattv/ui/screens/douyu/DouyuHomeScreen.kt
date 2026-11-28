package cattv.ui.screens.douyu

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
import cattv.repo.DouyuCate1
import cattv.repo.DouyuCate2
import cattv.repo.DouyuCate3
import cattv.repo.PagedResult
import cattv.state.AppState
import cattv.state.PlatformCatalogSnapshot
import cattv.state.SubscribedPartition
import cattv.ui.components.CatalogPillOption
import cattv.ui.components.LazyGridLoadMoreEffect
import cattv.ui.components.PlatformCatalogView
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val PAGE_SIZE = 20
private const val DOUYU_CACHE_KEY = "catalog:Douyu"

@Composable
fun DouyuHomeScreen(
  appState: AppState,
  modifier: Modifier = Modifier,
  douyuLoggedIn: Boolean = false,
  onOpenDouyuLogin: () -> Unit = {},
  onLogoutDouyu: () -> Unit = {},
) {
  val initialSnap = remember { appState.getCatalogSnapshot(DOUYU_CACHE_KEY) }

  var categories: List<DouyuCate1> by remember { mutableStateOf(emptyList()) }
  var selectedCate1: DouyuCate1? by remember { mutableStateOf(null) }
  var selectedCate2: DouyuCate2? by remember { mutableStateOf(null) }
  var cate3List: List<DouyuCate3> by remember { mutableStateOf(emptyList()) }
  var selectedCate3: DouyuCate3? by remember { mutableStateOf(null) }

  var rooms: List<Streamer> by remember { mutableStateOf(initialSnap?.rooms.orEmpty()) }
  var loading by remember { mutableStateOf(initialSnap == null) }
  var loadingMore by remember { mutableStateOf(false) }
  var hasMore by remember { mutableStateOf(initialSnap?.hasMore ?: true) }
  var page by remember { mutableIntStateOf(initialSnap?.page ?: 0) }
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
        cacheKey = DOUYU_CACHE_KEY,
        firstVisibleIndex = gridState.firstVisibleItemIndex,
        firstVisibleOffset = gridState.firstVisibleItemScrollOffset,
      )
    }
  }

  LaunchedEffect(Unit) {
    if (initialSnap == null) loading = true
    val data = runCatching { appState.repo.fetchDouyuCategories() }
      .onFailure {
        loading = false
        appState.platformSwitchLoading = false
      }
      .getOrNull() ?: return@LaunchedEffect
    categories = data.cate1List

    if (initialSnap != null) {
      val c1 = data.cate1List.firstOrNull { it.id == initialSnap.primaryKey } ?: data.cate1List.firstOrNull()
      val c2 = c1?.cate2List?.firstOrNull { it.id == initialSnap.secondaryKey } ?: c1?.cate2List?.firstOrNull()
      val fetchedC3 = if (c2 != null) appState.repo.fetchDouyuThreeCate(c2.id) else emptyList()
      cate3List = fetchedC3
      selectedCate3 = initialSnap.tertiaryKey?.let { tKey -> fetchedC3.firstOrNull { it.id == tKey } }
      selectedCate1 = c1
      selectedCate2 = c2
      loading = false
      appState.platformSwitchLoading = false
      return@LaunchedEffect
    }

    val savedParts = appState.currentPartition
      ?.takeIf { it.platform == Platform.Douyu }
      ?.id
      ?.split(':')
      .orEmpty()
    val savedType = savedParts.getOrNull(1).orEmpty()
    val savedId = savedParts.getOrNull(2).orEmpty()

    val savedCate2 = if (savedType == "c2" && savedId.isNotBlank()) {
      data.cate1List.asSequence().mapNotNull { c1 ->
        val c2 = c1.cate2List.firstOrNull { it.id == savedId }
        c2?.let { c1 to it }
      }.firstOrNull()
    } else {
      null
    }

    val c1 = savedCate2?.first ?: data.cate1List.firstOrNull()
    val c2 = savedCate2?.second ?: c1?.cate2List?.firstOrNull()
    if (c2 != null) {
      cate3List = appState.repo.fetchDouyuThreeCate(c2.id)
    }
    selectedCate1 = c1
    selectedCate2 = c2
    if (selectedCate2 == null) {
      loading = false
      appState.platformSwitchLoading = false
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
      page = 0
    }
    if (!hasMore) return

    if (reset) loading = true else loadingMore = true
    try {
      val result: PagedResult<Streamer> = if (selectedCate3 != null) {
        appState.repo.fetchDouyuLiveListByCate3(
          cate3Id = selectedCate3!!.id,
          page = (page + 1).coerceAtLeast(1),
          limit = PAGE_SIZE,
        )
      } else {
        appState.repo.fetchDouyuLiveListByCate2(
          cate2Id = cate2.id,
          offset = page * PAGE_SIZE,
          limit = PAGE_SIZE,
        )
      }

      val incoming = result.items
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
        cacheKey = DOUYU_CACHE_KEY,
        snapshot = PlatformCatalogSnapshot(
          primaryKey = selectedCate1?.id,
          secondaryKey = cate2.id,
          tertiaryKey = selectedCate3?.id,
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

  LaunchedEffect(selectedCate2?.id, selectedCate3?.id) {
    val cate2 = selectedCate2 ?: return@LaunchedEffect
    appState.currentPartition = when {
      selectedCate3 != null -> SubscribedPartition(
        id = "douyu:c3:${selectedCate3!!.id}",
        name = selectedCate3!!.name,
        platform = Platform.Douyu,
      )
      else -> SubscribedPartition(
        id = "douyu:c2:${cate2.id}",
        name = cate2.name,
        platform = Platform.Douyu,
      )
    }
    if (skipInitialFetch) {
      skipInitialFetch = false
      loading = false
      appState.platformSwitchLoading = false
      return@LaunchedEffect
    }
    delay(25)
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

  val currentPartition: SubscribedPartition? = when {
    selectedCate3 != null -> SubscribedPartition(
      id = "douyu:c3:${selectedCate3!!.id}",
      name = selectedCate3!!.name,
      platform = Platform.Douyu,
    )
    selectedCate2 != null -> SubscribedPartition(
      id = "douyu:c2:${selectedCate2!!.id}",
      name = selectedCate2!!.name,
      platform = Platform.Douyu,
    )
    else -> null
  }

  val primaryOptions = remember(categories) {
    categories.map { CatalogPillOption(key = it.id, label = it.name) }
  }
  val secondaryOptions = remember(selectedCate1) {
    selectedCate1?.cate2List.orEmpty().map { CatalogPillOption(key = it.id, label = it.name) }
  }
  val tertiaryOptions = remember(cate3List) {
    cate3List.map { CatalogPillOption(key = it.id, label = it.name) }
  }

  PlatformCatalogView(
    appState = appState,
    platformTitle = Platform.Douyu.title,
    primaryCategories = primaryOptions,
    selectedPrimaryKey = selectedCate1?.id,
    onSelectPrimary = { key ->
      val c1 = categories.firstOrNull { it.id == key } ?: return@PlatformCatalogView
      if (selectedCate1?.id == c1.id) return@PlatformCatalogView
      skipInitialFetch = false
      selectedCate1 = c1
      val nextC2 = c1.cate2List.firstOrNull()
      selectedCate3 = null
      selectedCate2 = nextC2
      scope.launch {
        cate3List = if (nextC2 != null) appState.repo.fetchDouyuThreeCate(nextC2.id) else emptyList()
      }
    },
    secondaryCategories = secondaryOptions,
    selectedSecondaryKey = selectedCate2?.id,
    onSelectSecondary = { key ->
      val nextC2 = selectedCate1?.cate2List?.firstOrNull { it.id == key } ?: return@PlatformCatalogView
      if (selectedCate2?.id == nextC2.id) return@PlatformCatalogView
      skipInitialFetch = false
      selectedCate3 = null
      selectedCate2 = nextC2
      scope.launch {
        cate3List = appState.repo.fetchDouyuThreeCate(nextC2.id)
      }
    },
    tertiaryCategories = tertiaryOptions,
    selectedTertiaryKey = selectedCate3?.id,
    onSelectTertiary = { key ->
      val nextC3 = if (key == null) null else cate3List.firstOrNull { it.id == key }
      if (selectedCate3?.id == nextC3?.id) return@PlatformCatalogView
      skipInitialFetch = false
      selectedCate3 = nextC3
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
    authLoggedIn = douyuLoggedIn,
    authPlatformLabel = "斗鱼",
    onAuthClick = if (douyuLoggedIn) onLogoutDouyu else onOpenDouyuLogin,
    modifier = modifier,
  )
}
