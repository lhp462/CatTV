package cattv.ui.screens.huya

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import cattv.model.Platform
import cattv.repo.HuyaCate1
import cattv.repo.HuyaCate2
import cattv.state.AppState
import cattv.state.SubscribedPartition
import cattv.ui.components.CatalogPillOption
import cattv.ui.components.PlatformCatalogView
import cattv.ui.screens.CatalogLoadMoreBinder
import cattv.ui.screens.rememberCatalogFeedController
import cattv.util.suspendRunCatching
import kotlinx.coroutines.Job

private const val PAGE_SIZE = 20
private const val HUYA_CACHE_KEY = "catalog:Huya"

@Composable
fun HuyaHomeScreen(
  appState: AppState,
  modifier: Modifier = Modifier,
) {
  val feed = rememberCatalogFeedController(
    appState = appState,
    cacheKey = HUYA_CACHE_KEY,
    initialPage = 1,
  )
  val initialSnap = feed.initialSnapshot

  val cachedInitial = remember { appState.repo.peekCachedHuyaCategories().orEmpty() }
  val initialC1 = remember(cachedInitial, initialSnap) {
    if (cachedInitial.isEmpty()) null
    else if (initialSnap != null) cachedInitial.firstOrNull { it.name == initialSnap.primaryKey } ?: cachedInitial.firstOrNull()
    else {
      val savedGid = appState.currentPartition?.takeIf { it.platform == Platform.Huya }?.id?.substringAfter("huya:", "")?.takeIf { it.isNotBlank() }
      cachedInitial.firstOrNull { c1 -> savedGid != null && c1.cate2List.any { it.gid == savedGid } } ?: cachedInitial.firstOrNull()
    }
  }
  val initialC2 = remember(initialC1, initialSnap) {
    if (initialC1 == null) null
    else if (initialSnap != null) initialC1.cate2List.firstOrNull { it.gid == initialSnap.secondaryKey } ?: initialC1.cate2List.firstOrNull()
    else {
      val savedGid = appState.currentPartition?.takeIf { it.platform == Platform.Huya }?.id?.substringAfter("huya:", "")?.takeIf { it.isNotBlank() }
      initialC1.cate2List.firstOrNull { it.gid == savedGid } ?: initialC1.cate2List.firstOrNull()
    }
  }

  var categories: List<HuyaCate1> by remember { mutableStateOf(cachedInitial) }
  var selectedCate1: HuyaCate1? by remember { mutableStateOf(initialC1) }
  var selectedCate2: HuyaCate2? by remember { mutableStateOf(initialC2) }
  var categoryReloadTrigger by remember { mutableIntStateOf(0) }

  fun triggerLoadPage(reset: Boolean, scrollTopOnComplete: Boolean = false, isRefresh: Boolean = false): Job? {
    val cate1 = selectedCate1
    val gid = selectedCate2?.gid ?: run {
      if (reset) feed.finishWithoutCategory()
      return null
    }
    return feed.loadPage(
      reset = reset,
      primaryKey = cate1?.name,
      secondaryKey = gid,
      scrollTopOnComplete = scrollTopOnComplete,
      isRefresh = isRefresh,
    ) { fetchPage, _, _ ->
      appState.repo.fetchHuyaLiveList(gid = gid, page = fetchPage, limit = PAGE_SIZE)
    }
  }

  LaunchedEffect(categoryReloadTrigger) {
    if (categories.isNotEmpty() && categoryReloadTrigger == 0) {
      if (initialSnap != null) {
        feed.loading = false
        appState.platformSwitchLoading = false
      }
      return@LaunchedEffect
    }
    if (initialSnap == null) feed.loading = true
    val data = suspendRunCatching { appState.repo.fetchHuyaCategories() }
      .onFailure { feed.finishWithoutCategory() }
      .getOrNull() ?: return@LaunchedEffect
    categories = data

    if (initialSnap != null) {
      val c1 = data.firstOrNull { it.name == initialSnap.primaryKey } ?: data.firstOrNull()
      val c2 = c1?.cate2List?.firstOrNull { it.gid == initialSnap.secondaryKey } ?: c1?.cate2List?.firstOrNull()
      selectedCate1 = c1
      selectedCate2 = c2
      feed.loading = false
      appState.platformSwitchLoading = false
      return@LaunchedEffect
    }

    val savedGid = appState.currentPartition?.takeIf { it.platform == Platform.Huya }?.id?.substringAfter("huya:", "")?.takeIf { it.isNotBlank() }
    val saved = savedGid?.let { gid ->
      data.asSequence().mapNotNull { c1 -> c1.cate2List.firstOrNull { it.gid == gid }?.let { c1 to it } }.firstOrNull()
    }
    selectedCate1 = saved?.first ?: data.firstOrNull()
    selectedCate2 = saved?.second ?: selectedCate1?.cate2List?.firstOrNull()
    if (selectedCate2 == null) feed.finishWithoutCategory()
  }

  LaunchedEffect(selectedCate2?.gid) {
    val cate2 = selectedCate2 ?: return@LaunchedEffect
    appState.currentPartition = SubscribedPartition(id = "huya:${cate2.gid}", name = cate2.name, platform = Platform.Huya)
    if (feed.skipInitialFetch) {
      feed.skipInitialFetch = false
      feed.loading = false
      appState.platformSwitchLoading = false
      return@LaunchedEffect
    }
    triggerLoadPage(reset = true, scrollTopOnComplete = true)?.join()
  }

  CatalogLoadMoreBinder(controller = feed) {
    triggerLoadPage(reset = false)?.join()
  }

  val currentPartition = selectedCate2?.let {
    SubscribedPartition(id = "huya:${it.gid}", name = it.name, platform = Platform.Huya)
  }
  val primaryOptions = remember(categories) { categories.map { CatalogPillOption(key = it.name, label = it.name) } }
  val secondaryOptions = remember(selectedCate1) { selectedCate1?.cate2List.orEmpty().map { CatalogPillOption(key = it.gid, label = it.name) } }

  PlatformCatalogView(
    appState = appState,
    platformTitle = Platform.Huya.title,
    primaryCategories = primaryOptions,
    selectedPrimaryKey = selectedCate1?.name,
    onSelectPrimary = { key ->
      val c1 = categories.firstOrNull { it.name == key } ?: return@PlatformCatalogView
      if (selectedCate1?.name == c1.name) return@PlatformCatalogView
      feed.cancelPendingLoad()
      selectedCate1 = c1
      selectedCate2 = c1.cate2List.firstOrNull()
    },
    secondaryCategories = secondaryOptions,
    selectedSecondaryKey = selectedCate2?.gid,
    onSelectSecondary = { key ->
      val next = selectedCate1?.cate2List?.firstOrNull { it.gid == key } ?: return@PlatformCatalogView
      if (selectedCate2?.gid == next.gid) return@PlatformCatalogView
      feed.cancelPendingLoad()
      selectedCate2 = next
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
        categoryReloadTrigger += 1
      } else {
        triggerLoadPage(reset = true, scrollTopOnComplete = true, isRefresh = true)
      }
    },
    gridState = feed.gridState,
    modifier = modifier,
  )
}
