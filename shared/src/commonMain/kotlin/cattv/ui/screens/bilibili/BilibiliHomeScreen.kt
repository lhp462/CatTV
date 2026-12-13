package cattv.ui.screens.bilibili

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import cattv.model.Platform
import cattv.repo.BilibiliCate1
import cattv.repo.BilibiliCate2
import cattv.state.AppState
import cattv.state.SubscribedPartition
import cattv.ui.components.CatalogPillOption
import cattv.ui.components.PlatformCatalogView
import cattv.ui.screens.CatalogLoadMoreBinder
import cattv.ui.screens.rememberCatalogFeedController
import cattv.util.suspendRunCatching
import kotlinx.coroutines.Job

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
  val feed = rememberCatalogFeedController(
    appState = appState,
    cacheKey = BILIBILI_CACHE_KEY,
    initialPage = 1,
  )
  val initialSnap = feed.initialSnapshot

  val cachedInitial = remember { appState.repo.peekCachedBilibiliCategories().orEmpty() }
  val initialC1 = remember(cachedInitial, initialSnap) {
    if (cachedInitial.isEmpty()) null
    else if (initialSnap != null) {
      val pId = initialSnap.primaryKey?.toIntOrNull()
      cachedInitial.firstOrNull { it.parentAreaId == pId } ?: cachedInitial.firstOrNull()
    } else {
      val parts = appState.currentPartition?.takeIf { it.platform == Platform.Bilibili }?.id?.split(':').orEmpty()
      val sp = parts.getOrNull(1)?.toIntOrNull()
      val sa = parts.getOrNull(2)?.toIntOrNull()
      cachedInitial.firstOrNull { c1 -> sp != null && sa != null && c1.cate2List.any { it.parentAreaId == sp && it.areaId == sa } }
        ?: cachedInitial.firstOrNull()
    }
  }
  val initialC2 = remember(initialC1, initialSnap) {
    if (initialC1 == null) null
    else if (initialSnap != null) {
      initialC1.cate2List.firstOrNull { "${it.parentAreaId}:${it.areaId}" == initialSnap.secondaryKey } ?: initialC1.cate2List.firstOrNull()
    } else {
      val parts = appState.currentPartition?.takeIf { it.platform == Platform.Bilibili }?.id?.split(':').orEmpty()
      val sp = parts.getOrNull(1)?.toIntOrNull()
      val sa = parts.getOrNull(2)?.toIntOrNull()
      initialC1.cate2List.firstOrNull { it.parentAreaId == sp && it.areaId == sa } ?: initialC1.cate2List.firstOrNull()
    }
  }

  var categories: List<BilibiliCate1> by remember { mutableStateOf(cachedInitial) }
  var selectedCate1: BilibiliCate1? by remember { mutableStateOf(initialC1) }
  var selectedCate2: BilibiliCate2? by remember { mutableStateOf(initialC2) }
  var categoryReloadTrigger by remember { mutableIntStateOf(0) }

  fun triggerLoadPage(reset: Boolean, scrollTopOnComplete: Boolean = false, isRefresh: Boolean = false): Job? {
    val cate1 = selectedCate1
    val cate2 = selectedCate2 ?: run {
      if (reset) feed.finishWithoutCategory()
      return null
    }
    return feed.loadPage(
      reset = reset,
      primaryKey = cate1?.parentAreaId?.toString(),
      secondaryKey = "${cate2.parentAreaId}:${cate2.areaId}",
      scrollTopOnComplete = scrollTopOnComplete,
      isRefresh = isRefresh,
    ) { fetchPage, _, _ ->
      appState.repo.fetchBilibiliLiveList(
        parentAreaId = cate2.parentAreaId,
        areaId = cate2.areaId,
        page = fetchPage,
        pageSize = PAGE_SIZE,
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
    val data = suspendRunCatching { appState.repo.fetchBilibiliCategories() }
      .onFailure { feed.finishWithoutCategory() }
      .getOrNull() ?: return@LaunchedEffect
    categories = data

    if (initialSnap != null) {
      val pId = initialSnap.primaryKey?.toIntOrNull()
      val c1 = data.firstOrNull { it.parentAreaId == pId } ?: data.firstOrNull()
      val c2 = c1?.cate2List?.firstOrNull { "${it.parentAreaId}:${it.areaId}" == initialSnap.secondaryKey }
        ?: c1?.cate2List?.firstOrNull()
      selectedCate1 = c1
      selectedCate2 = c2
      feed.loading = false
      appState.platformSwitchLoading = false
      return@LaunchedEffect
    }

    val parts = appState.currentPartition?.takeIf { it.platform == Platform.Bilibili }?.id?.split(':').orEmpty()
    val sp = parts.getOrNull(1)?.toIntOrNull()
    val sa = parts.getOrNull(2)?.toIntOrNull()
    val saved = if (sp != null && sa != null) {
      data.asSequence().mapNotNull { c1 -> c1.cate2List.firstOrNull { it.parentAreaId == sp && it.areaId == sa }?.let { c1 to it } }.firstOrNull()
    } else null
    selectedCate1 = saved?.first ?: data.firstOrNull()
    selectedCate2 = saved?.second ?: selectedCate1?.cate2List?.firstOrNull()
    if (selectedCate2 == null) feed.finishWithoutCategory()
  }

  LaunchedEffect(selectedCate2?.parentAreaId, selectedCate2?.areaId) {
    val cate2 = selectedCate2 ?: return@LaunchedEffect
    appState.currentPartition = SubscribedPartition(
      id = "bilibili:${cate2.parentAreaId}:${cate2.areaId}",
      name = cate2.name,
      platform = Platform.Bilibili,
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
    SubscribedPartition(id = "bilibili:${it.parentAreaId}:${it.areaId}", name = it.name, platform = Platform.Bilibili)
  }
  val primaryOptions = remember(categories) { categories.map { CatalogPillOption(key = it.parentAreaId.toString(), label = it.name) } }
  val secondaryOptions = remember(selectedCate1) {
    selectedCate1?.cate2List.orEmpty().map { CatalogPillOption(key = "${it.parentAreaId}:${it.areaId}", label = it.name) }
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
      feed.cancelPendingLoad()
      selectedCate1 = c1
      selectedCate2 = c1.cate2List.firstOrNull()
    },
    secondaryCategories = secondaryOptions,
    selectedSecondaryKey = selectedSecondaryKey,
    onSelectSecondary = { key ->
      val next = selectedCate1?.cate2List?.firstOrNull { "${it.parentAreaId}:${it.areaId}" == key } ?: return@PlatformCatalogView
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
    showAuthAction = true,
    authLoggedIn = bilibiliLoggedIn,
    authPlatformLabel = "B站",
    onAuthClick = if (bilibiliLoggedIn) onLogoutBilibili else onOpenBilibiliLogin,
    modifier = modifier,
  )
}
