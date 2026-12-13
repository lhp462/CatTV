package cattv.ui.screens

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import cattv.model.Platform
import cattv.repo.PagedResult
import cattv.state.AppState
import cattv.state.SubscribedPartition
import cattv.ui.components.CatalogPillOption
import cattv.ui.components.PlatformCatalogView
import kotlinx.coroutines.Job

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
  val pageSize = if (platform == Platform.Douyin) 15 else 20

  // Keep selectedPartitionId stable across subscription list updates unless the active partition was removed.
  var selectedPartitionId by remember(cacheKey) {
    val snap = appState.getCatalogSnapshot(cacheKey)
    val initialId = snap?.primaryKey
      ?: appState.currentPartition?.takeIf { it.platform == platform }?.id
      ?: partitions.first().id
    mutableStateOf(initialId)
  }
  val selectedPartition = remember(partitions, selectedPartitionId) {
    partitions.firstOrNull { it.id == selectedPartitionId } ?: partitions.first()
  }
  LaunchedEffect(selectedPartition.id) {
    if (selectedPartitionId != selectedPartition.id) {
      selectedPartitionId = selectedPartition.id
    }
  }

  val feed = rememberCatalogFeedController(
    appState = appState,
    cacheKey = cacheKey,
    initialPage = 0,
    useOffsetCursor = platform == Platform.Douyin,
    snapshotMatches = { it.primaryKey == selectedPartition.id },
  )

  fun triggerLoadPage(reset: Boolean, scrollTopOnComplete: Boolean = false, isRefresh: Boolean = false): Job? {
    val partitionSnapshot = selectedPartition
    val key = partitionSnapshot.id
    if (key.isBlank()) {
      if (reset) feed.finishWithoutCategory()
      return null
    }
    return feed.loadPage(
      reset = reset,
      primaryKey = partitionSnapshot.id,
      secondaryKey = null,
      scrollTopOnComplete = scrollTopOnComplete,
      isRefresh = isRefresh,
    ) { fetchPage, fetchOffset, fetchToken ->
      when (platform) {
        Platform.Douyu -> {
          val parts = key.split(':')
          val id = parts.getOrNull(2).orEmpty()
          if (parts.getOrNull(1) == "c3") {
            appState.repo.fetchDouyuLiveListByCate3(cate3Id = id, page = (fetchPage + 1).coerceAtLeast(1), limit = pageSize)
          } else {
            appState.repo.fetchDouyuLiveListByCate2(cate2Id = id, offset = fetchPage * pageSize, limit = pageSize)
          }
        }
        Platform.Huya -> {
          val gid = key.substringAfter("huya:", missingDelimiterValue = "")
          appState.repo.fetchHuyaLiveList(gid = gid, page = (fetchPage + 1).coerceAtLeast(1), limit = pageSize)
        }
        Platform.Douyin -> {
          val parts = key.split(':')
          appState.repo.fetchDouyinPartitionLiveList(
            partition = parts.getOrNull(2).orEmpty(),
            partitionType = parts.getOrNull(1).orEmpty(),
            offset = fetchOffset,
            limit = pageSize,
            msToken = fetchToken,
          )
        }
        Platform.Bilibili -> {
          val parts = key.split(':')
          appState.repo.fetchBilibiliLiveList(
            parentAreaId = parts.getOrNull(1)?.toIntOrNull() ?: 0,
            areaId = parts.getOrNull(2)?.toIntOrNull() ?: 0,
            page = (fetchPage + 1).coerceAtLeast(1),
            pageSize = pageSize,
          )
        }
        else -> PagedResult(emptyList())
      }
    }
  }

  LaunchedEffect(selectedPartition.id) {
    appState.currentPartition = selectedPartition
    if (feed.skipInitialFetch) {
      feed.skipInitialFetch = false
      feed.loading = false
      appState.platformSwitchLoading = false
      return@LaunchedEffect
    }
    triggerLoadPage(reset = true, scrollTopOnComplete = true)?.join()
  }

  CatalogLoadMoreBinder(
    controller = feed,
    enabledExtra = !appState.platformSwitchLoading,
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
      feed.cancelPendingLoad()
      selectedPartitionId = p.id
      appState.currentPartition = p
    },
    secondaryCategories = emptyList(),
    selectedSecondaryKey = null,
    onSelectSecondary = {},
    currentPartition = selectedPartition,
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
      triggerLoadPage(reset = true, scrollTopOnComplete = true, isRefresh = true)
    },
    gridState = feed.gridState,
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
