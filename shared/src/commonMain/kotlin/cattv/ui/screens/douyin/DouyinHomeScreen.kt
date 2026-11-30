package cattv.ui.screens.douyin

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
import cattv.repo.DouyinCate1
import cattv.repo.DouyinCate2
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

private const val PAGE_SIZE = 15
private const val DOUYIN_CACHE_KEY = "catalog:Douyin"

private fun generateMsToken(length: Int = 107): String {
  val charset = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
  return buildString(length) {
    repeat(length) { append(charset[Random.nextInt(charset.length)]) }
  }
}

@Composable
fun DouyinHomeScreen(
  appState: AppState,
  modifier: Modifier = Modifier,
) {
  val initialSnap = remember { appState.getCatalogSnapshot(DOUYIN_CACHE_KEY) }

  var categories: List<DouyinCate1> by remember { mutableStateOf(emptyList()) }
  var selectedCate1: DouyinCate1? by remember { mutableStateOf(null) }
  var selectedCate2: DouyinCate2? by remember { mutableStateOf(null) }

  var rooms by remember { mutableStateOf<List<Streamer>>(initialSnap?.rooms.orEmpty()) }
  var loading by remember { mutableStateOf(initialSnap == null) }
  var loadingMore by remember { mutableStateOf(false) }
  var hasMore by remember { mutableStateOf(initialSnap?.hasMore ?: true) }
  var offset by remember { mutableIntStateOf(initialSnap?.offset ?: 0) }
  var msToken by remember { mutableStateOf(generateMsToken()) }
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
        cacheKey = DOUYIN_CACHE_KEY,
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

    val fetchOffset = offset
    val fetchToken = msToken
    val job = scope.launch {
      try {
        val resp: PagedResult<Streamer> = suspendRunCatching {
          appState.repo.fetchDouyinPartitionLiveList(
            partition = cate2.partition,
            partitionType = cate2.partitionType,
            offset = fetchOffset,
            limit = PAGE_SIZE,
            msToken = fetchToken,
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
        offset = fetchOffset + incoming.size
        appState.saveCatalogSnapshot(
          cacheKey = DOUYIN_CACHE_KEY,
          snapshot = PlatformCatalogSnapshot(
            primaryKey = cate1?.name,
            secondaryKey = "${cate2.partitionType}:${cate2.partition}",
            rooms = merged,
            page = 0,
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

  LaunchedEffect(Unit) {
    if (initialSnap == null) loading = true
    val data = suspendRunCatching { appState.repo.fetchDouyinCategories() }
      .onFailure {
        loading = false
        appState.platformSwitchLoading = false
      }
      .getOrNull() ?: return@LaunchedEffect
    categories = data

    if (initialSnap != null) {
      val c1 = data.firstOrNull { it.name == initialSnap.primaryKey } ?: data.firstOrNull()
      val c2 = c1?.cate2List?.firstOrNull { "${it.partitionType}:${it.partition}" == initialSnap.secondaryKey }
        ?: c1?.cate2List?.firstOrNull()
      selectedCate1 = c1
      selectedCate2 = c2
      loading = false
      appState.platformSwitchLoading = false
      return@LaunchedEffect
    }

    val savedParts = appState.currentPartition
      ?.takeIf { it.platform == Platform.Douyin }
      ?.id
      ?.split(':')
      .orEmpty()
    val savedPartitionType = savedParts.getOrNull(1).orEmpty()
    val savedPartition = savedParts.getOrNull(2).orEmpty()

    val saved = if (savedPartitionType.isNotBlank() && savedPartition.isNotBlank()) {
      data.asSequence().mapNotNull { c1 ->
        val c2 = c1.cate2List.firstOrNull { it.partitionType == savedPartitionType && it.partition == savedPartition }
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

  LaunchedEffect(selectedCate2?.partition, selectedCate2?.partitionType) {
    val cate2 = selectedCate2 ?: return@LaunchedEffect
    appState.currentPartition = SubscribedPartition(
      id = "douyin:${cate2.partitionType}:${cate2.partition}",
      name = cate2.name,
      platform = Platform.Douyin,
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
      id = "douyin:${it.partitionType}:${it.partition}",
      name = it.name,
      platform = Platform.Douyin,
    )
  }

  val primaryOptions = remember(categories) {
    categories.map { CatalogPillOption(key = it.name, label = it.name) }
  }
  val secondaryOptions = remember(selectedCate1) {
    selectedCate1?.cate2List.orEmpty().map {
      CatalogPillOption(key = "${it.partitionType}:${it.partition}", label = it.name)
    }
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
      loadJob?.cancel()
      requestGen += 1
      skipInitialFetch = false
      selectedCate1 = c1
      selectedCate2 = c1.cate2List.firstOrNull()
    },
    secondaryCategories = secondaryOptions,
    selectedSecondaryKey = selectedSecondaryKey,
    onSelectSecondary = { key ->
      val next = selectedCate1?.cate2List?.firstOrNull { "${it.partitionType}:${it.partition}" == key } ?: return@PlatformCatalogView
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
    modifier = modifier,
  )
}
