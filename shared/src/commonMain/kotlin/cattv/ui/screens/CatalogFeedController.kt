package cattv.ui.screens

import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import cattv.model.Streamer
import cattv.repo.PagedResult
import cattv.state.AppState
import cattv.state.PlatformCatalogSnapshot
import cattv.ui.components.LazyGridLoadMoreEffect
import cattv.util.suspendRunCatching
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

private const val MS_TOKEN_CHARSET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"

fun generateMsToken(length: Int = 107): String = buildString(length) {
  repeat(length) { append(MS_TOKEN_CHARSET[Random.nextInt(MS_TOKEN_CHARSET.length)]) }
}

/**
 * Reusable paging, deduplication, cancellation-generation, and scroll/snapshot coordinator shared
 * across Douyu / Huya / Bilibili / Douyin / SimpleMode catalog screens.
 */
enum class FeedFailure { Initial, Refresh, Append }

@Stable
class CatalogFeedController(
  private val appState: AppState,
  private val cacheKey: String,
  private val initialPage: Int,
  val initialSnapshot: PlatformCatalogSnapshot?,
  val gridState: LazyGridState,
  private val scope: CoroutineScope,
  private val useOffsetCursor: Boolean = false,
) {
  private val entries = mutableStateListOf<Streamer>().apply { addAll(initialSnapshot?.rooms.orEmpty()) }
  private val ids = entries.mapTo(HashSet()) { it.roomId }
  val rooms: List<Streamer> get() = entries.toList()
  val canAppend get() = failure == null || failure == FeedFailure.Refresh
  var failure by mutableStateOf<FeedFailure?>(null)
    private set
  var loading: Boolean by mutableStateOf(initialSnapshot == null)
  var loadingMore: Boolean by mutableStateOf(false)
    private set
  var hasMore: Boolean by mutableStateOf(initialSnapshot?.hasMore ?: true)
    private set
  var page: Int by mutableIntStateOf(initialSnapshot?.page ?: initialPage)
    private set
  var offset: Int by mutableIntStateOf(initialSnapshot?.offset ?: 0)
    private set
  var msToken: String by mutableStateOf(initialSnapshot?.msToken ?: if (useOffsetCursor) generateMsToken() else "")
    private set
  var refreshing: Boolean by mutableStateOf(false)
    private set
  var skipInitialFetch: Boolean by mutableStateOf(initialSnapshot != null)

  private var loadJob: Job? = null
  private var requestGen: Int = 0

  fun cancelPendingLoad() {
    requestGen += 1
    loadJob?.cancel()
    loadJob = null
    skipInitialFetch = false
    hasMore = false
    failure = null
    loadingMore = false
    refreshing = false
  }

  fun finishWithoutCategory() {
    failure = FeedFailure.Initial
    hasMore = false
    loading = false
    loadingMore = false
    refreshing = false
    appState.platformSwitchLoading = false
  }

  fun onDisposeSaveScroll() {
    loadJob?.cancel()
    loadJob = null
    appState.updateCatalogScrollPosition(
      cacheKey = cacheKey,
      firstVisibleIndex = gridState.firstVisibleItemIndex,
      firstVisibleOffset = gridState.firstVisibleItemScrollOffset,
    )
  }

  fun loadPage(
    reset: Boolean,
    primaryKey: String?,
    secondaryKey: String?,
    tertiaryKey: String? = null,
    scrollTopOnComplete: Boolean = false,
    isRefresh: Boolean = false,
    fetch: suspend (page: Int, offset: Int, msToken: String) -> PagedResult<Streamer>,
  ): Job? {
    if (!reset && (refreshing || loading || loadingMore || !hasMore || loadJob?.isActive == true)) {
      return null
    }

    val retain = reset && isRefresh && entries.isNotEmpty()
    if (reset) {
      requestGen++
      loadJob?.cancel()
      if (!retain) {
        entries.clear()
        ids.clear()
        hasMore = false
      }
      loading = !retain
      loadingMore = false
      refreshing = isRefresh
    } else {
      loadingMore = true
    }
    failure = null
    val myGen = requestGen
    val fetchPage = if (reset) initialPage else page
    val fetchOffset = if (reset) 0 else offset
    val fetchToken = if (reset && useOffsetCursor) generateMsToken() else msToken
    val job = scope.launch {
      try {
        val result = suspendRunCatching { fetch(fetchPage, fetchOffset, fetchToken) }
        ensureActive()
        if (myGen != requestGen) return@launch
        val resp = result.getOrElse {
          failure = when {
            retain -> FeedFailure.Refresh
            reset -> FeedFailure.Initial
            else -> FeedFailure.Append
          }
          return@launch
        }
        if (reset) {
          entries.clear()
          ids.clear()
        }
        val added = resp.items.filter { ids.add(it.roomId) }
        entries.addAll(added)
        hasMore = added.isNotEmpty() && (resp.hasMore ?: (resp.total?.let { entries.size < it } ?: true))
        if (useOffsetCursor) offset = fetchOffset + resp.items.size
        page = fetchPage + 1
        msToken = fetchToken
        appState.saveCatalogSnapshot(
          cacheKey = cacheKey,
          snapshot = PlatformCatalogSnapshot(
            primaryKey = primaryKey,
            secondaryKey = secondaryKey,
            tertiaryKey = tertiaryKey,
            rooms = rooms,
            msToken = msToken.takeIf { useOffsetCursor },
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
          if (reset) {
            loading = false
            refreshing = false
            appState.platformSwitchLoading = false
          } else {
            loadingMore = false
          }
        }
      }
    }
    loadJob = job
    return job
  }
}

@Composable
fun rememberCatalogFeedController(
  appState: AppState,
  cacheKey: String,
  initialPage: Int = 1,
  useOffsetCursor: Boolean = false,
  snapshotMatches: (PlatformCatalogSnapshot) -> Boolean = { true },
): CatalogFeedController {
  val initialSnap = remember(cacheKey) {
    appState.getCatalogSnapshot(cacheKey)?.takeIf(snapshotMatches)
  }
  val gridState = rememberLazyGridState(
    initialFirstVisibleItemIndex = initialSnap?.firstVisibleIndex ?: 0,
    initialFirstVisibleItemScrollOffset = initialSnap?.firstVisibleOffset ?: 0,
  )
  val scope = rememberCoroutineScope()
  val controller = remember(cacheKey, gridState, scope) {
    CatalogFeedController(
      appState = appState,
      cacheKey = cacheKey,
      initialPage = initialPage,
      initialSnapshot = initialSnap,
      gridState = gridState,
      scope = scope,
      useOffsetCursor = useOffsetCursor,
    )
  }
  DisposableEffect(controller) {
    onDispose { controller.onDisposeSaveScroll() }
  }
  return controller
}

@Composable
fun CatalogLoadMoreBinder(
  controller: CatalogFeedController,
  enabledExtra: Boolean = true,
  onLoadMore: suspend () -> Unit,
) {
  LazyGridLoadMoreEffect(
    gridState = controller.gridState,
    enabled = enabledExtra && controller.canAppend && !controller.refreshing && !controller.loading && !controller.loadingMore && controller.hasMore,
    itemCount = controller.rooms.size,
    onLoadMore = onLoadMore,
  )
}
