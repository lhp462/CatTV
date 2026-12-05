package cattv.ui.screens

import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
  var rooms: List<Streamer> by mutableStateOf(initialSnapshot?.rooms.orEmpty())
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
  var msToken: String by mutableStateOf(generateMsToken())
    private set
  var refreshing: Boolean by mutableStateOf(false)
    private set
  var skipInitialFetch: Boolean by mutableStateOf(initialSnapshot != null)

  private var loadJob: Job? = null
  private var requestGen: Int = 0

  fun cancelPendingLoad() {
    loadJob?.cancel()
    loadJob = null
    requestGen += 1
    skipInitialFetch = false
    loadingMore = false
    refreshing = false
  }

  fun finishWithoutCategory() {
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
    if (!reset && (loading || loadingMore || !hasMore || loadJob?.isActive == true)) {
      return null
    }

    val myGen = if (reset) {
      loadJob?.cancel()
      requestGen += 1
      rooms = emptyList()
      hasMore = true
      page = initialPage
      offset = 0
      if (useOffsetCursor) msToken = generateMsToken()
      loading = true
      loadingMore = false
      refreshing = isRefresh
      requestGen
    } else {
      loadingMore = true
      requestGen
    }

    val fetchPage = page
    val fetchOffset = offset
    val fetchToken = msToken
    val job = scope.launch {
      try {
        val resp = suspendRunCatching { fetch(fetchPage, fetchOffset, fetchToken) }
          .getOrElse { PagedResult(emptyList(), total = null) }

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
        if (useOffsetCursor) {
          offset = fetchOffset + incoming.size
        }
        page = fetchPage + 1
        appState.saveCatalogSnapshot(
          cacheKey = cacheKey,
          snapshot = PlatformCatalogSnapshot(
            primaryKey = primaryKey,
            secondaryKey = secondaryKey,
            tertiaryKey = tertiaryKey,
            rooms = merged,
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
    enabled = enabledExtra && !controller.loading && !controller.loadingMore && controller.hasMore,
    itemCount = controller.rooms.size,
    onLoadMore = onLoadMore,
  )
}
