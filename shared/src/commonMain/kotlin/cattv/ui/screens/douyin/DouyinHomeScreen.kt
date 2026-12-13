package cattv.ui.screens.douyin

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import cattv.model.Platform
import cattv.repo.DouyinCate1
import cattv.repo.DouyinCate2
import cattv.state.AppState
import cattv.state.SubscribedPartition
import cattv.ui.components.CatalogPillOption
import cattv.ui.components.PlatformCatalogView
import cattv.ui.screens.CatalogLoadMoreBinder
import cattv.ui.screens.rememberCatalogFeedController
import cattv.util.suspendRunCatching
import kotlinx.coroutines.Job

private const val PAGE_SIZE = 15
private const val DOUYIN_CACHE_KEY = "catalog:Douyin"

@Composable
fun DouyinHomeScreen(
  appState: AppState,
  modifier: Modifier = Modifier,
) {
  val feed = rememberCatalogFeedController(
    appState = appState,
    cacheKey = DOUYIN_CACHE_KEY,
    initialPage = 0,
    useOffsetCursor = true,
  )
  val initialSnap = feed.initialSnapshot

  val cachedInitial = remember { appState.repo.peekCachedDouyinCategories().orEmpty() }
  val initialC1 = remember(cachedInitial, initialSnap) {
    if (cachedInitial.isEmpty()) null
    else if (initialSnap != null) cachedInitial.firstOrNull { it.name == initialSnap.primaryKey } ?: cachedInitial.firstOrNull()
    else {
      val parts = appState.currentPartition?.takeIf { it.platform == Platform.Douyin }?.id?.split(':').orEmpty()
      val st = parts.getOrNull(1).orEmpty()
      val sp = parts.getOrNull(2).orEmpty()
      cachedInitial.firstOrNull { c1 -> st.isNotBlank() && sp.isNotBlank() && c1.cate2List.any { it.partitionType == st && it.partition == sp } }
        ?: cachedInitial.firstOrNull()
    }
  }
  val initialC2 = remember(initialC1, initialSnap) {
    if (initialC1 == null) null
    else if (initialSnap != null) {
      initialC1.cate2List.firstOrNull { "${it.partitionType}:${it.partition}" == initialSnap.secondaryKey } ?: initialC1.cate2List.firstOrNull()
    } else {
      val parts = appState.currentPartition?.takeIf { it.platform == Platform.Douyin }?.id?.split(':').orEmpty()
      val st = parts.getOrNull(1).orEmpty()
      val sp = parts.getOrNull(2).orEmpty()
      initialC1.cate2List.firstOrNull { it.partitionType == st && it.partition == sp } ?: initialC1.cate2List.firstOrNull()
    }
  }

  var categories: List<DouyinCate1> by remember { mutableStateOf(cachedInitial) }
  var selectedCate1: DouyinCate1? by remember { mutableStateOf(initialC1) }
  var selectedCate2: DouyinCate2? by remember { mutableStateOf(initialC2) }
  var categoryReloadTrigger by remember { mutableIntStateOf(0) }

  fun triggerLoadPage(reset: Boolean, scrollTopOnComplete: Boolean = false, isRefresh: Boolean = false): Job? {
    val cate1 = selectedCate1
    val cate2 = selectedCate2 ?: run {
      if (reset) feed.finishWithoutCategory()
      return null
    }
    return feed.loadPage(
      reset = reset,
      primaryKey = cate1?.name,
      secondaryKey = "${cate2.partitionType}:${cate2.partition}",
      scrollTopOnComplete = scrollTopOnComplete,
      isRefresh = isRefresh,
    ) { _, fetchOffset, fetchToken ->
      appState.repo.fetchDouyinPartitionLiveList(
        partition = cate2.partition,
        partitionType = cate2.partitionType,
        offset = fetchOffset,
        limit = PAGE_SIZE,
        msToken = fetchToken,
      )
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
    val data = suspendRunCatching { appState.repo.fetchDouyinCategories() }
      .onFailure { feed.finishWithoutCategory() }
      .getOrNull() ?: return@LaunchedEffect
    categories = data

    if (initialSnap != null) {
      val c1 = data.firstOrNull { it.name == initialSnap.primaryKey } ?: data.firstOrNull()
      val c2 = c1?.cate2List?.firstOrNull { "${it.partitionType}:${it.partition}" == initialSnap.secondaryKey }
        ?: c1?.cate2List?.firstOrNull()
      selectedCate1 = c1
      selectedCate2 = c2
      feed.loading = false
      appState.platformSwitchLoading = false
      return@LaunchedEffect
    }

    val parts = appState.currentPartition?.takeIf { it.platform == Platform.Douyin }?.id?.split(':').orEmpty()
    val st = parts.getOrNull(1).orEmpty()
    val sp = parts.getOrNull(2).orEmpty()
    val saved = if (st.isNotBlank() && sp.isNotBlank()) {
      data.asSequence().mapNotNull { c1 -> c1.cate2List.firstOrNull { it.partitionType == st && it.partition == sp }?.let { c1 to it } }.firstOrNull()
    } else null
    selectedCate1 = saved?.first ?: data.firstOrNull()
    selectedCate2 = saved?.second ?: selectedCate1?.cate2List?.firstOrNull()
    if (selectedCate2 == null) feed.finishWithoutCategory()
  }

  LaunchedEffect(selectedCate2?.partition, selectedCate2?.partitionType) {
    val cate2 = selectedCate2 ?: return@LaunchedEffect
    appState.currentPartition = SubscribedPartition(
      id = "douyin:${cate2.partitionType}:${cate2.partition}",
      name = cate2.name,
      platform = Platform.Douyin,
    )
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
    SubscribedPartition(id = "douyin:${it.partitionType}:${it.partition}", name = it.name, platform = Platform.Douyin)
  }
  val primaryOptions = remember(categories) { categories.map { CatalogPillOption(key = it.name, label = it.name) } }
  val secondaryOptions = remember(selectedCate1) {
    selectedCate1?.cate2List.orEmpty().map { CatalogPillOption(key = "${it.partitionType}:${it.partition}", label = it.name) }
  }
  val selectedSecondaryKey = selectedCate2?.let { "${it.partitionType}:${it.partition}" }

  PlatformCatalogView(
    appState = appState,
    platformTitle = Platform.Douyin.title,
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
    selectedSecondaryKey = selectedSecondaryKey,
    onSelectSecondary = { key ->
      val next = selectedCate1?.cate2List?.firstOrNull { "${it.partitionType}:${it.partition}" == key } ?: return@PlatformCatalogView
      if (selectedSecondaryKey == key) return@PlatformCatalogView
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
