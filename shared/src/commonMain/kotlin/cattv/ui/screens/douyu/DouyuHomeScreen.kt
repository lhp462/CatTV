package cattv.ui.screens.douyu

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import cattv.model.Platform
import cattv.repo.DouyuCate1
import cattv.repo.DouyuCate2
import cattv.repo.DouyuCate3
import cattv.state.AppState
import cattv.state.SubscribedPartition
import cattv.ui.components.CatalogPillOption
import cattv.ui.components.PlatformCatalogView
import cattv.ui.screens.CatalogLoadMoreBinder
import cattv.ui.screens.rememberCatalogFeedController
import cattv.util.suspendRunCatching
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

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
  val feed = rememberCatalogFeedController(
    appState = appState,
    cacheKey = DOUYU_CACHE_KEY,
    initialPage = 0,
  )
  val initialSnap = feed.initialSnapshot

  // Synchronously seed categories from in-memory cache so returning from PlayerScreen never flashes a 1-frame layout jump.
  val cachedInitial = remember { appState.repo.peekCachedDouyuCategories()?.cate1List.orEmpty() }
  val initialC1 = remember(cachedInitial, initialSnap) {
    if (cachedInitial.isEmpty()) null
    else if (initialSnap != null) cachedInitial.firstOrNull { it.id == initialSnap.primaryKey } ?: cachedInitial.firstOrNull()
    else {
      val savedId = appState.currentPartition?.takeIf { it.platform == Platform.Douyu }?.id?.split(':')?.takeIf { it.getOrNull(1) == "c2" }?.getOrNull(2)
      cachedInitial.firstOrNull { c1 -> savedId != null && c1.cate2List.any { it.id == savedId } } ?: cachedInitial.firstOrNull()
    }
  }
  val initialC2 = remember(initialC1, initialSnap) {
    if (initialC1 == null) null
    else if (initialSnap != null) initialC1.cate2List.firstOrNull { it.id == initialSnap.secondaryKey } ?: initialC1.cate2List.firstOrNull()
    else {
      val savedId = appState.currentPartition?.takeIf { it.platform == Platform.Douyu }?.id?.split(':')?.takeIf { it.getOrNull(1) == "c2" }?.getOrNull(2)
      initialC1.cate2List.firstOrNull { it.id == savedId } ?: initialC1.cate2List.firstOrNull()
    }
  }

  val cachedInitialC3 = remember(initialC2) {
    initialC2?.let { appState.repo.peekCachedDouyuThreeCate(it.id) }
  }
  val initialC3 = remember(cachedInitialC3, initialSnap) {
    if (initialSnap != null && cachedInitialC3 != null) {
      initialSnap.tertiaryKey?.let { tKey -> cachedInitialC3.firstOrNull { it.id == tKey } }
    } else {
      null
    }
  }

  var categories: List<DouyuCate1> by remember { mutableStateOf(cachedInitial) }
  var selectedCate1: DouyuCate1? by remember { mutableStateOf(initialC1) }
  var selectedCate2: DouyuCate2? by remember { mutableStateOf(initialC2) }
  var cate3List: List<DouyuCate3> by remember { mutableStateOf(cachedInitialC3.orEmpty()) }
  var selectedCate3: DouyuCate3? by remember { mutableStateOf(initialC3) }
  var loadedCate3ForCate2Id by remember { mutableStateOf<String?>(if (cachedInitialC3 != null) initialC2?.id else null) }
  var pendingRestoreTertiaryKey by remember {
    mutableStateOf(if (initialSnap?.tertiaryKey != null && cachedInitialC3 == null) initialSnap.tertiaryKey else null)
  }
  var categoryReloadTrigger by remember { mutableIntStateOf(0) }

  LaunchedEffect(categoryReloadTrigger) {
    if (categories.isNotEmpty() && categoryReloadTrigger == 0) {
      if (initialSnap != null) {
        feed.loading = false
        appState.platformSwitchLoading = false
      }
      return@LaunchedEffect
    }

    if (initialSnap == null) feed.loading = true
    val data = suspendRunCatching { appState.repo.fetchDouyuCategories() }
      .onFailure { feed.finishWithoutCategory() }
      .getOrNull() ?: return@LaunchedEffect
    categories = data.cate1List

    if (initialSnap != null && categoryReloadTrigger == 0) {
      val c1 = data.cate1List.firstOrNull { it.id == initialSnap.primaryKey } ?: data.cate1List.firstOrNull()
      val c2 = c1?.cate2List?.firstOrNull { it.id == initialSnap.secondaryKey } ?: c1?.cate2List?.firstOrNull()
      val cachedC3 = c2?.let { appState.repo.peekCachedDouyuThreeCate(it.id) }
      if (cachedC3 != null) {
        cate3List = cachedC3
        loadedCate3ForCate2Id = c2.id
        selectedCate3 = pendingRestoreTertiaryKey?.let { tKey -> cachedC3.firstOrNull { it.id == tKey } }
        pendingRestoreTertiaryKey = null
      } else if (c2 == null) {
        pendingRestoreTertiaryKey = null
      }
      selectedCate1 = c1
      selectedCate2 = c2
      feed.loading = false
      appState.platformSwitchLoading = false
      return@LaunchedEffect
    }

    val savedParts = appState.currentPartition?.takeIf { it.platform == Platform.Douyu }?.id?.split(':').orEmpty()
    val savedCate2 = if (savedParts.getOrNull(1) == "c2" && !savedParts.getOrNull(2).isNullOrBlank()) {
      val savedId = savedParts[2]
      data.cate1List.asSequence().mapNotNull { c1 -> c1.cate2List.firstOrNull { it.id == savedId }?.let { c1 to it } }.firstOrNull()
    } else null

    val c1 = savedCate2?.first ?: data.cate1List.firstOrNull()
    val c2 = savedCate2?.second ?: c1?.cate2List?.firstOrNull()
    val cachedC3 = c2?.let { appState.repo.peekCachedDouyuThreeCate(it.id) }
    if (cachedC3 != null) {
      cate3List = cachedC3
      loadedCate3ForCate2Id = c2.id
    } else {
      cate3List = emptyList()
      loadedCate3ForCate2Id = null
    }
    selectedCate3 = null
    pendingRestoreTertiaryKey = null
    selectedCate1 = c1
    selectedCate2 = c2
    if (c2 == null) feed.finishWithoutCategory()
  }

  LaunchedEffect(selectedCate2?.id) {
    val cate2 = selectedCate2
    if (cate2 == null) {
      cate3List = emptyList()
      loadedCate3ForCate2Id = null
      return@LaunchedEffect
    }
    if (loadedCate3ForCate2Id == cate2.id) return@LaunchedEffect
    val cached = appState.repo.peekCachedDouyuThreeCate(cate2.id)
    val resolved = if (cached != null) {
      cached
    } else {
      cate3List = emptyList()
      suspendRunCatching { appState.repo.fetchDouyuThreeCate(cate2.id) }.getOrDefault(emptyList())
    }
    ensureActive()
    cate3List = resolved
    val pendingKey = pendingRestoreTertiaryKey
    if (pendingKey != null) {
      selectedCate3 = resolved.firstOrNull { it.id == pendingKey }
      pendingRestoreTertiaryKey = null
    }
    loadedCate3ForCate2Id = cate2.id
  }

  fun triggerLoadPage(reset: Boolean, scrollTopOnComplete: Boolean = false, isRefresh: Boolean = false): Job? {
    val cate1 = selectedCate1
    val cate2 = selectedCate2 ?: run {
      if (reset) feed.finishWithoutCategory()
      return null
    }
    val cate3 = selectedCate3
    return feed.loadPage(
      reset = reset,
      primaryKey = cate1?.id,
      secondaryKey = cate2.id,
      tertiaryKey = cate3?.id,
      scrollTopOnComplete = scrollTopOnComplete,
      isRefresh = isRefresh,
    ) { fetchPage, _, _ ->
      if (cate3 != null) {
        appState.repo.fetchDouyuLiveListByCate3(cate3Id = cate3.id, page = (fetchPage + 1).coerceAtLeast(1), limit = PAGE_SIZE)
      } else {
        appState.repo.fetchDouyuLiveListByCate2(cate2Id = cate2.id, offset = fetchPage * PAGE_SIZE, limit = PAGE_SIZE)
      }
    }
  }

  val waitingForCate3Restore = pendingRestoreTertiaryKey != null &&
    (selectedCate2 == null || loadedCate3ForCate2Id != selectedCate2?.id)

  LaunchedEffect(selectedCate2?.id, selectedCate3?.id, waitingForCate3Restore) {
    val cate2 = selectedCate2 ?: return@LaunchedEffect
    if (waitingForCate3Restore) return@LaunchedEffect
    appState.currentPartition = selectedCate3?.let {
      SubscribedPartition(id = "douyu:c3:${it.id}", name = it.name, platform = Platform.Douyu)
    } ?: SubscribedPartition(id = "douyu:c2:${cate2.id}", name = cate2.name, platform = Platform.Douyu)
    if (feed.skipInitialFetch) {
      feed.skipInitialFetch = false
      feed.loading = false
      appState.platformSwitchLoading = false
      return@LaunchedEffect
    }
    feed.cancelPendingLoad()
    delay(25)
    triggerLoadPage(reset = true, scrollTopOnComplete = true)?.join()
  }

  CatalogLoadMoreBinder(controller = feed) {
    triggerLoadPage(reset = false)?.join()
  }

  val currentPartition: SubscribedPartition? = selectedCate3?.let {
    SubscribedPartition(id = "douyu:c3:${it.id}", name = it.name, platform = Platform.Douyu)
  } ?: selectedCate2?.let {
    SubscribedPartition(id = "douyu:c2:${it.id}", name = it.name, platform = Platform.Douyu)
  }

  val primaryOptions = remember(categories) { categories.map { CatalogPillOption(key = it.id, label = it.name) } }
  val secondaryOptions = remember(selectedCate1) { selectedCate1?.cate2List.orEmpty().map { CatalogPillOption(key = it.id, label = it.name) } }
  val tertiaryOptions = remember(cate3List) { cate3List.map { CatalogPillOption(key = it.id, label = it.name) } }

  PlatformCatalogView(
    appState = appState,
    platformTitle = Platform.Douyu.title,
    primaryCategories = primaryOptions,
    selectedPrimaryKey = selectedCate1?.id,
    onSelectPrimary = { key ->
      val c1 = categories.firstOrNull { it.id == key } ?: return@PlatformCatalogView
      if (selectedCate1?.id == c1.id) return@PlatformCatalogView
      feed.cancelPendingLoad()
      pendingRestoreTertiaryKey = null
      selectedCate1 = c1
      val nextC2 = c1.cate2List.firstOrNull()
      val cachedC3 = nextC2?.let { appState.repo.peekCachedDouyuThreeCate(it.id) }
      cate3List = cachedC3.orEmpty()
      loadedCate3ForCate2Id = if (cachedC3 != null) nextC2?.id else null
      selectedCate3 = null
      selectedCate2 = nextC2
    },
    secondaryCategories = secondaryOptions,
    selectedSecondaryKey = selectedCate2?.id,
    onSelectSecondary = { key ->
      val nextC2 = selectedCate1?.cate2List?.firstOrNull { it.id == key } ?: return@PlatformCatalogView
      if (selectedCate2?.id == nextC2.id) return@PlatformCatalogView
      feed.cancelPendingLoad()
      pendingRestoreTertiaryKey = null
      val cachedC3 = appState.repo.peekCachedDouyuThreeCate(nextC2.id)
      cate3List = cachedC3.orEmpty()
      loadedCate3ForCate2Id = if (cachedC3 != null) nextC2.id else null
      selectedCate3 = null
      selectedCate2 = nextC2
    },
    tertiaryCategories = tertiaryOptions,
    selectedTertiaryKey = selectedCate3?.id,
    onSelectTertiary = { key ->
      val nextC3 = if (key == null) null else cate3List.firstOrNull { it.id == key }
      if (selectedCate3?.id == nextC3?.id) return@PlatformCatalogView
      feed.cancelPendingLoad()
      pendingRestoreTertiaryKey = null
      selectedCate3 = nextC3
    },
    currentPartition = currentPartition,
    rooms = feed.rooms,
    loading = feed.loading,
    loadingMore = feed.loadingMore,
    hasMore = feed.hasMore,
    failure = feed.failure,
    onRetryAppend = { triggerLoadPage(reset = false) },
    refreshing = feed.refreshing,
    onRefresh = {
      if (feed.refreshing || feed.loading) return@PlatformCatalogView
      feed.skipInitialFetch = false
      if (categories.isEmpty() || selectedCate2 == null) {
        pendingRestoreTertiaryKey = null
        categoryReloadTrigger += 1
      } else {
        triggerLoadPage(reset = true, scrollTopOnComplete = true, isRefresh = true)
      }
    },
    gridState = feed.gridState,
    showAuthAction = true,
    authLoggedIn = douyuLoggedIn,
    authPlatformLabel = "斗鱼",
    onAuthClick = if (douyuLoggedIn) onLogoutDouyu else onOpenDouyuLogin,
    modifier = modifier,
  )
}
