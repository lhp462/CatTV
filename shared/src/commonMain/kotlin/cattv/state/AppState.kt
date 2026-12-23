package cattv.state

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import cattv.model.Platform
import cattv.model.Streamer
import cattv.repo.CatTvRepository
import cattv.repo.fake.FakeCatTvRepository
import cattv.ui.player.VideoRenderMode
import cattv.ui.player.VideoSharpenMode
import cattv.ui.system.UiFormFactorMode
import cattv.util.suspendRunCatching
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

private const val CATALOG_SNAPSHOT_TTL_MINUTES = 6L
private const val CATALOG_ROOM_BUDGET = 1440
private const val CATALOG_SNAPSHOT_MAX_ENTRIES = 12
private const val SCROLL_POSITION_MAX_ENTRIES = 16

@Immutable
@Serializable
data class SubscribedPartition(
  val id: String,
  val name: String,
  val platform: Platform? = null,
)

@Immutable
data class PlatformCatalogSnapshot(
  val primaryKey: String?,
  val secondaryKey: String?,
  val tertiaryKey: String? = null,
  val rooms: List<Streamer>,
  val page: Int,
  val offset: Int = 0,
  val hasMore: Boolean,
  val firstVisibleIndex: Int = 0,
  val firstVisibleOffset: Int = 0,
  val msToken: String? = null,
  val savedAtMark: TimeMark = TimeSource.Monotonic.markNow(),
)

@Stable
class AppState(
  val repo: CatTvRepository,
  private val subscriptionStore: SubscriptionStore,
) {
  var preferences by mutableStateOf(subscriptionStore.loadViewingPreferences())
    private set
  var recentlyWatched by mutableStateOf(if (preferences.rememberViewing) subscriptionStore.loadRecentlyWatched().take(20) else emptyList())
    private set
  var homeFilter by mutableStateOf("all")
  var visibleFollowKeys: (() -> Set<String>)? = null
  private val searchCache = linkedMapOf<Pair<Platform, String>, Pair<TimeMark, List<Streamer>>>()

  fun cachedSearch(platform: Platform, query: String): List<Streamer>? {
    val hit = searchCache[platform to query] ?: return null
    return hit.second.takeIf { hit.first.elapsedNow().inWholeSeconds < 120 || lastFocusedStreamerKey != null }
  }

  fun cacheSearch(platform: Platform, query: String, results: List<Streamer>) {
    val key = platform to query
    searchCache.remove(key)
    if (searchCache.size >= 8) searchCache.remove(searchCache.keys.first())
    searchCache[key] = TimeSource.Monotonic.markNow() to results
  }

  fun updatePreferences(value: ViewingPreferences) {
    if (value == preferences) return
    val wasRemembering = preferences.rememberViewing
    preferences = value
    subscriptionStore.saveViewingPreferences(value)
    if (wasRemembering && !value.rememberViewing) clearRecentlyWatched()
  }

  fun removeRecentlyWatched(room: Streamer) {
    val key = streamerKey(room)
    recentlyWatched = recentlyWatched.filterNot { streamerKey(it) == key }
    subscriptionStore.saveRecentlyWatched(recentlyWatched)
    if (recentlyWatched.isEmpty() && homeFilter == "recent") homeFilter = "all"
  }

  fun clearRecentlyWatched() {
    recentlyWatched = emptyList()
    subscriptionStore.saveRecentlyWatched(emptyList())
    if (homeFilter == "recent") homeFilter = "all"
  }

  fun recordPlayback(streamer: Streamer) {
    if (!preferences.rememberViewing || recentlyWatched.firstOrNull() == streamer) return
    val key = streamerKey(streamer)
    recentlyWatched = (listOf(streamer) + recentlyWatched.filterNot { streamerKey(it) == key }).take(20)
    subscriptionStore.saveRecentlyWatched(recentlyWatched)
  }

  var themeMode: ThemeMode by mutableStateOf(ThemeMode.System)
  var uiFormFactorMode: UiFormFactorMode by mutableStateOf(UiFormFactorMode.Auto)
  var videoSharpenMode: VideoSharpenMode by mutableStateOf(VideoSharpenMode.Off)
  var videoRenderMode: VideoRenderMode by mutableStateOf(VideoRenderMode.Auto)
  var tvOverscanSafeArea: Boolean by mutableStateOf(false)
  var landscapeDanmakuFontScale: Float by mutableStateOf(1.2f)
  var danmakuFontScale: Float by mutableStateOf(1.0f)
  var danmakuOpacity: Float by mutableStateOf(1.0f)
  var danmakuAreaFraction: Float by mutableStateOf(0.5f)
  var platformSwitchLoading: Boolean by mutableStateOf(false)
  var selectedPlatform: Platform by mutableStateOf(Platform.Douyu)
  var currentScreen: Screen by mutableStateOf(Screen.Home)
  var currentStreamer: Streamer? by mutableStateOf(null)
  var playerPlaylist: List<Streamer> by mutableStateOf(emptyList())
  var lastFocusedStreamerKey: String? by mutableStateOf(null)
  var lastSearchQuery: String by mutableStateOf("")
  private var playerReturnScreen: Screen? by mutableStateOf(null)
  private var searchReturnScreen: Screen? by mutableStateOf(null)
  var playerFullscreen: Boolean by mutableStateOf(false)
  var currentPartition: SubscribedPartition? by mutableStateOf(null)
  var bilibiliLoggedIn: Boolean by mutableStateOf(false)
  var douyuLoggedIn: Boolean by mutableStateOf(false)

  val followedStreamers = mutableStateListOf<Streamer>()
  val pinnedFollowedStreamerKeys = mutableStateListOf<String>()
  val subscribedPartitions = mutableStateListOf<SubscribedPartition>()
  val danmuBlockKeywords = mutableStateListOf<String>()
  val searchHistory = mutableStateListOf<String>()
  private val simpleModeByPlatform = mutableStateMapOf<Platform, Boolean>()
  private val catalogSnapshots = LinkedHashMap<String, PlatformCatalogSnapshot>()
  private val scrollPositions = LinkedHashMap<String, Pair<Int, Int>>()
  private val followRefreshLock = Mutex()
  private var followRefreshInFlight: CompletableDeferred<Unit>? = null

  val liveFollowedCount: Int by derivedStateOf {
    followedStreamers.count { it.isLive }
  }
  val followedKeySet: Set<String> by derivedStateOf {
    followedStreamers.asSequence().map { streamerKey(it) }.toHashSet()
  }
  val pinnedKeySet: Set<String> by derivedStateOf {
    pinnedFollowedStreamerKeys.toHashSet()
  }
  private val subscribedPartitionKeySet: Set<String> by derivedStateOf {
    subscribedPartitions.asSequence().map { partitionKey(it) }.toHashSet()
  }

  init {
    themeMode = subscriptionStore.loadThemeMode()
    uiFormFactorMode = subscriptionStore.loadUiFormFactorMode()
    videoSharpenMode = subscriptionStore.loadVideoSharpenMode()
    videoRenderMode = subscriptionStore.loadVideoRenderMode()
    tvOverscanSafeArea = subscriptionStore.loadTvOverscanSafeArea()
    followedStreamers.addAll(subscriptionStore.loadFollowedStreamers())
    pinnedFollowedStreamerKeys.addAll(subscriptionStore.loadPinnedFollowedStreamerKeys())
    subscribedPartitions.addAll(subscriptionStore.loadSubscribedPartitions())
    danmuBlockKeywords.addAll(subscriptionStore.loadDanmuBlockKeywords())
    searchHistory.addAll(subscriptionStore.loadSearchHistory())
    landscapeDanmakuFontScale = subscriptionStore.loadLandscapeDanmakuFontScale()
    danmakuFontScale = subscriptionStore.loadDanmakuFontScale()
    danmakuOpacity = subscriptionStore.loadDanmakuOpacity()
    danmakuAreaFraction = subscriptionStore.loadDanmakuAreaFraction()

    subscriptionStore.loadSimpleModeByPlatform().forEach { entry ->
      simpleModeByPlatform[entry.platform] = entry.enabled && subscribedPartitions.any { it.platform == entry.platform }
    }
  }

  val dockSelectedScreen: Screen
    get() = when (currentScreen) {
      Screen.Search -> searchReturnScreen ?: Screen.Home
      else -> currentScreen
    }

  fun streamerKey(streamer: Streamer): String = "${streamer.platform.name}:${streamer.roomId}"

  fun isFollowed(streamer: Streamer): Boolean = followedKeySet.contains(streamerKey(streamer))

  fun toggleFollow(streamer: Streamer) {
    val key = streamerKey(streamer)
    val index = followedStreamers.indexOfFirst { streamerKey(it) == key }
    var pinChanged = false
    if (index >= 0) {
      followedStreamers.removeAt(index)
      pinChanged = pinnedFollowedStreamerKeys.remove(key)
    } else {
      followedStreamers.add(streamer)
    }
    if (pinChanged) {
      subscriptionStore.saveFollowAndPinState(followedStreamers.toList(), pinnedFollowedStreamerKeys.toList())
    } else {
      subscriptionStore.saveFollowedStreamers(followedStreamers.toList())
    }
  }

  fun isPinned(streamer: Streamer): Boolean = pinnedKeySet.contains(streamerKey(streamer))

  fun togglePinnedFollowedStreamer(streamer: Streamer) {
    val key = streamerKey(streamer)
    var followChanged = false
    if (!isFollowed(streamer)) {
      followedStreamers.add(streamer)
      followChanged = true
    }
    if (pinnedFollowedStreamerKeys.contains(key)) {
      pinnedFollowedStreamerKeys.remove(key)
    } else {
      pinnedFollowedStreamerKeys.add(key)
    }
    if (followChanged) {
      subscriptionStore.saveFollowAndPinState(followedStreamers.toList(), pinnedFollowedStreamerKeys.toList())
    } else {
      subscriptionStore.savePinnedFollowedStreamerKeys(pinnedFollowedStreamerKeys.toList())
    }
  }

  fun setPinnedFollowedStreamers(keys: List<String>) {
    val trimmed = keys.asSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
    pinnedFollowedStreamerKeys.clear()
    pinnedFollowedStreamerKeys.addAll(trimmed.distinct())
    subscriptionStore.savePinnedFollowedStreamerKeys(pinnedFollowedStreamerKeys.toList())
  }

  fun moveFollowedStreamerToTop(streamer: Streamer) {
    val key = streamerKey(streamer)
    val idx = followedStreamers.indexOfFirst { streamerKey(it) == key }
    if (idx <= 0) return
    val item = followedStreamers.removeAt(idx)
    followedStreamers.add(0, item)
    subscriptionStore.saveFollowedStreamers(followedStreamers.toList())
  }

  fun addSearchHistory(rawKeyword: String) {
    val trimmed = rawKeyword.trim().take(48)
    if (trimmed.isEmpty()) return
    val existingIdx = searchHistory.indexOfFirst { it.equals(trimmed, ignoreCase = true) }
    if (existingIdx == 0) return
    if (existingIdx > 0) {
      searchHistory.removeAt(existingIdx)
    }
    searchHistory.add(0, trimmed)
    while (searchHistory.size > 12) {
      searchHistory.removeAt(searchHistory.lastIndex)
    }
    subscriptionStore.saveSearchHistory(searchHistory.toList())
  }

  fun clearSearchHistory() {
    searchCache.clear()
    if (searchHistory.isEmpty()) return
    searchHistory.clear()
    subscriptionStore.saveSearchHistory(emptyList())
  }

  fun consumeLastFocusedStreamerKey(expectedKey: String? = null): String? {
    val current = lastFocusedStreamerKey ?: return null
    if (expectedKey != null && current != expectedKey) return null
    lastFocusedStreamerKey = null
    return current
  }

  suspend fun refreshBilibiliLoginState(): Boolean {
    val loggedIn = suspendRunCatching { repo.isBilibiliLoggedIn() }.getOrDefault(false)
    bilibiliLoggedIn = loggedIn
    return loggedIn
  }

  suspend fun refreshDouyuLoginState(): Boolean {
    val loggedIn = suspendRunCatching { repo.isDouyuLoggedIn() }.getOrDefault(false)
    douyuLoggedIn = loggedIn
    return loggedIn
  }

  suspend fun refreshAuthStates() {
    refreshBilibiliLoginState()
    refreshDouyuLoginState()
  }

  suspend fun logoutBilibili() {
    suspendRunCatching { repo.clearBilibiliCookie() }
    bilibiliLoggedIn = false
  }

  suspend fun logoutDouyu() {
    suspendRunCatching { repo.clearDouyuCookie() }
    douyuLoggedIn = false
  }

  fun getCatalogSnapshot(cacheKey: String): PlatformCatalogSnapshot? {
    val snap = catalogSnapshots[cacheKey] ?: return null
    val restoring = currentScreen == Screen.Platform && lastFocusedStreamerKey != null
    if (snap.rooms.isEmpty() || (!restoring && snap.savedAtMark.elapsedNow().inWholeMinutes >= CATALOG_SNAPSHOT_TTL_MINUTES)) {
      catalogSnapshots.remove(cacheKey)
      return null
    }
    catalogSnapshots.remove(cacheKey)
    catalogSnapshots[cacheKey] = snap
    return snap
  }

  private fun putScrollPositionLru(cacheKey: String, pos: Pair<Int, Int>) {
    scrollPositions.remove(cacheKey)
    while (scrollPositions.size >= SCROLL_POSITION_MAX_ENTRIES) {
      val eldest = scrollPositions.keys.firstOrNull() ?: break
      scrollPositions.remove(eldest)
    }
    scrollPositions[cacheKey] = pos
  }

  fun saveCatalogSnapshot(cacheKey: String, snapshot: PlatformCatalogSnapshot) {
    catalogSnapshots.remove(cacheKey)
    if (snapshot.rooms.isEmpty() || snapshot.rooms.size > CATALOG_ROOM_BUDGET) return
    val iterator = catalogSnapshots.entries.iterator()
    while (iterator.hasNext()) {
      val entry = iterator.next()
      if (entry.value.savedAtMark.elapsedNow().inWholeMinutes >= CATALOG_SNAPSHOT_TTL_MINUTES) {
        iterator.remove()
      }
    }
    // Evict whole least-recently-used feeds. A cursor is only valid for the complete prefix.
    var count = catalogSnapshots.values.sumOf { it.rooms.size } + snapshot.rooms.size
    while (catalogSnapshots.isNotEmpty() &&
      (catalogSnapshots.size >= CATALOG_SNAPSHOT_MAX_ENTRIES || count > CATALOG_ROOM_BUDGET)) {
      val key = catalogSnapshots.keys.first()
      count -= catalogSnapshots.remove(key)!!.rooms.size
    }
    val index = snapshot.firstVisibleIndex.coerceIn(0, snapshot.rooms.lastIndex)
    catalogSnapshots[cacheKey] = snapshot.copy(firstVisibleIndex = index)
    putScrollPositionLru(cacheKey, index to snapshot.firstVisibleOffset)
  }

  fun getScrollPosition(cacheKey: String): Pair<Int, Int> {
    val existing = scrollPositions.remove(cacheKey) ?: return 0 to 0
    scrollPositions[cacheKey] = existing
    return existing
  }

  fun updateCatalogScrollPosition(cacheKey: String, firstVisibleIndex: Int, firstVisibleOffset: Int) {
    val safeIndex = firstVisibleIndex.coerceAtLeast(0)
    val safeOffset = firstVisibleOffset.coerceAtLeast(0)
    putScrollPositionLru(cacheKey, safeIndex to safeOffset)
    val existing = catalogSnapshots[cacheKey] ?: return
    catalogSnapshots[cacheKey] = existing.copy(
      firstVisibleIndex = safeIndex.coerceAtMost(existing.rooms.lastIndex),
      firstVisibleOffset = safeOffset,
    )
  }

  fun updateLandscapeDanmakuFontScale(value: Float) {
    landscapeDanmakuFontScale = value.coerceIn(0.85f, 2.0f)
    subscriptionStore.saveLandscapeDanmakuFontScale(landscapeDanmakuFontScale)
  }

  fun updateDanmakuFontScale(value: Float) {
    danmakuFontScale = value.coerceIn(0.85f, 1.3f)
    subscriptionStore.saveDanmakuFontScale(danmakuFontScale)
  }

  fun updateDanmakuOpacity(value: Float) {
    danmakuOpacity = value.coerceIn(0.35f, 1.0f)
    subscriptionStore.saveDanmakuOpacity(danmakuOpacity)
  }

  fun updateDanmakuAreaFraction(value: Float) {
    danmakuAreaFraction = value.coerceIn(0.25f, 1.0f)
    subscriptionStore.saveDanmakuAreaFraction(danmakuAreaFraction)
  }

  fun updateVideoSharpenMode(mode: VideoSharpenMode) {
    if (videoSharpenMode == mode) return
    videoSharpenMode = mode
    subscriptionStore.saveVideoSharpenMode(mode)
  }

  fun updateVideoRenderMode(mode: VideoRenderMode) {
    if (videoRenderMode == mode) return
    videoRenderMode = mode
    subscriptionStore.saveVideoRenderMode(mode)
  }

  fun updateTvOverscanSafeArea(enabled: Boolean) {
    if (tvOverscanSafeArea == enabled) return
    tvOverscanSafeArea = enabled
    subscriptionStore.saveTvOverscanSafeArea(enabled)
  }

  fun updateThemeMode(mode: ThemeMode) {
    if (themeMode == mode) return
    themeMode = mode
    subscriptionStore.saveThemeMode(mode)
  }

  fun toggleDayNight() {
    themeMode = when (themeMode) {
      ThemeMode.Dark -> ThemeMode.Light
      ThemeMode.Light, ThemeMode.System -> ThemeMode.Dark
    }
    subscriptionStore.saveThemeMode(themeMode)
  }

  fun updateUiFormFactorMode(mode: UiFormFactorMode) {
    uiFormFactorMode = mode
    subscriptionStore.saveUiFormFactorMode(mode)
  }

  fun isSimpleMode(platform: Platform): Boolean = simpleModeByPlatform[platform] ?: false

  val simpleModeForSelectedPlatform: Boolean
    get() = isSimpleMode(selectedPlatform)

  fun toggleSimpleModeForSelectedPlatform() {
    val p = selectedPlatform
    val next = !(simpleModeByPlatform[p] ?: false)
    setSimpleMode(p, next)
  }

  private fun setSimpleMode(p: Platform, next: Boolean) {
    simpleModeByPlatform[p] = next
    val entries = simpleModeByPlatform.entries.map { (platform, enabled) -> SimpleModeEntry(platform = platform, enabled = enabled) }
    subscriptionStore.saveSimpleModeByPlatform(entries)
  }

  /**
   * Refreshes followed-streamer cards in batched in-place updates (preserving LazyVerticalGrid scroll
   * offsets & TV focus while avoiding per-card recomposition storms). Concurrent callers coalesce onto
   * the single in-flight refresh.
   */
  suspend fun refreshFollowedStreamerCards() {
    val (existing, ours) = followRefreshLock.withLock {
      val active = followRefreshInFlight
      if (active != null && active.isActive) {
        active to null
      } else {
        val created = CompletableDeferred<Unit>()
        followRefreshInFlight = created
        null to created
      }
    }
    if (existing != null) {
      existing.await()
      return
    }
    var anyChanged = false
    var failure: Throwable? = null
    try {
      val pinned = pinnedKeySet
      val visible = visibleFollowKeys?.invoke().orEmpty()
      val buckets = List(6) { ArrayList<Streamer>() }
      for (room in followedStreamers) {
        val key = streamerKey(room)
        val priority = when {
          key in visible && key in pinned -> 0
          key in visible -> 1
          key in pinned -> 2
          room.isLive -> 3
          room.platform == selectedPlatform -> 4
          else -> 5
        }
        buckets[priority].add(room)
      }
      val snapshot = buckets.flatten()
      if (snapshot.isEmpty()) return
      val updates = Channel<Pair<String, Streamer>>(capacity = 48)
      val pending = Channel<Streamer>(snapshot.size)
      snapshot.forEach { pending.trySend(it) }
      pending.close()

      fun applyBatchOnMain(batch: List<Pair<String, Streamer>>) {
        if (batch.isEmpty()) return
        // Rebuild per batch so a user reorder or unfollow during IO cannot update another room.
        val indices = HashMap<String, Int>(followedStreamers.size)
        followedStreamers.forEachIndexed { index, room -> indices[streamerKey(room)] = index }
        for ((key, fresh) in batch) {
          val index = indices[key] ?: continue
          if (followedStreamers[index] != fresh) {
            followedStreamers[index] = fresh
            anyChanged = true
          }
        }
      }

      coroutineScope {
        val consumer = launch(Dispatchers.Main.immediate) {
          val pending = ArrayList<Pair<String, Streamer>>(8)
          for (first in updates) {
            pending.add(first)
            // Coalesce closely arriving results into a single UI mutation frame.
            delay(180L)
            while (true) {
              val next = updates.tryReceive().getOrNull() ?: break
              pending.add(next)
            }
            applyBatchOnMain(pending)
            pending.clear()
          }
          if (pending.isNotEmpty()) {
            applyBatchOnMain(pending)
            pending.clear()
          }
        }

        try {
          // Bounded workers consume the priority queue without starting one coroutine per room.
          List(minOf(snapshot.size, 6)) {
            async(Dispatchers.Default) {
              for (s in pending) {
                val fresh = suspendRunCatching { repo.fetchFollowedStreamerSnapshot(s) }
                  .getOrNull()
                  ?.copy(platform = s.platform, roomId = s.roomId)
                  ?: continue
                updates.send(streamerKey(s) to fresh)
              }
            }
          }.awaitAll()
        } finally {
          updates.close()
        }
        consumer.join()
      }
    } catch (t: Throwable) {
      failure = t
      throw t
    } finally {
      withContext(NonCancellable) {
        if (anyChanged) {
          subscriptionStore.saveFollowedStreamers(followedStreamers.toList())
        }
        val err = failure
        if (err != null && err !is CancellationException) {
          ours!!.completeExceptionally(err)
        } else {
          ours!!.complete(Unit)
        }
        followRefreshLock.withLock {
          if (followRefreshInFlight === ours) followRefreshInFlight = null
        }
      }
    }
  }

  fun moveFollowedStreamer(fromIndex: Int, toIndex: Int, persist: Boolean = true) {
    if (fromIndex == toIndex) return
    if (fromIndex !in 0 until followedStreamers.size) return
    if (toIndex !in 0 until followedStreamers.size) return

    val item = followedStreamers.removeAt(fromIndex)
    followedStreamers.add(index = toIndex, element = item)
    if (persist) {
      subscriptionStore.saveFollowedStreamers(followedStreamers.toList())
    }
  }

  fun persistFollowedStreamers() {
    subscriptionStore.saveFollowedStreamers(followedStreamers.toList())
  }

  private fun partitionKey(p: SubscribedPartition): String = "${p.platform?.name ?: "any"}:${p.id}"

  fun isPartitionSubscribed(p: SubscribedPartition): Boolean =
    subscribedPartitionKeySet.contains(partitionKey(p))

  fun togglePartition(p: SubscribedPartition) {
    val key = partitionKey(p)
    val index = subscribedPartitions.indexOfFirst { partitionKey(it) == key }
    if (index >= 0) {
      subscribedPartitions.removeAt(index)
      p.platform?.let { platform ->
        if (isSimpleMode(platform) && subscribedPartitions.none { it.platform == platform }) {
          setSimpleMode(platform, false)
        }
      }
    } else {
      subscribedPartitions.add(p)
    }
    subscriptionStore.saveSubscribedPartitions(subscribedPartitions.toList())
  }

  private fun normalizeDanmuBlockKeywords(keywords: List<String>): List<String> {
    val seen = HashSet<String>()
    val out = ArrayList<String>()
    for (raw in keywords) {
      val trimmed = raw.trim()
      if (trimmed.isEmpty()) continue
      val normalized = trimmed.take(40)
      val key = normalized.lowercase()
      if (!seen.add(key)) continue
      out.add(normalized)
      if (out.size >= 40) break
    }
    return out
  }

  fun setDanmuBlockKeywords(keywords: List<String>) {
    val next = normalizeDanmuBlockKeywords(keywords)
    danmuBlockKeywords.clear()
    danmuBlockKeywords.addAll(next)
    subscriptionStore.saveDanmuBlockKeywords(next)
  }

  fun mergeDanmuBlockKeywords(keywords: List<String>): Int {
    val existing = danmuBlockKeywords.mapTo(HashSet()) { it.lowercase() }
    val merged = danmuBlockKeywords.toMutableList()
    var added = 0
    for (raw in keywords) {
      val trimmed = raw.trim()
      if (trimmed.isEmpty()) continue
      val normalized = trimmed.take(40)
      val key = normalized.lowercase()
      if (!existing.add(key)) continue
      merged.add(normalized)
      added += 1
      if (merged.size >= 40) break
    }
    if (added > 0) setDanmuBlockKeywords(merged)
    return added
  }

  fun mergeFollowedStreamers(incoming: List<Streamer>): Int {
    if (incoming.isEmpty()) return 0
    val existing = followedStreamers.asSequence().map { streamerKey(it) }.toHashSet()
    val added = incoming.filter { existing.add(streamerKey(it)) }
    if (added.isEmpty()) return 0
    followedStreamers.addAll(added)
    subscriptionStore.saveFollowedStreamers(followedStreamers.toList())
    return added.size
  }

  fun mergeSubscribedPartitions(incoming: List<SubscribedPartition>): Int {
    if (incoming.isEmpty()) return 0
    val existing = subscribedPartitions.asSequence().map { partitionKey(it) }.toHashSet()
    val added = incoming.filter { existing.add(partitionKey(it)) }
    if (added.isEmpty()) return 0
    subscribedPartitions.addAll(added)
    subscriptionStore.saveSubscribedPartitions(subscribedPartitions.toList())
    return added.size
  }

  fun openHome() {
    platformSwitchLoading = false
    playerFullscreen = false
    currentStreamer = null
    currentScreen = Screen.Home
  }

  fun selectPlatform(platform: Platform) {
    if (currentScreen == Screen.Platform && selectedPlatform == platform) {
      platformSwitchLoading = false
      return
    }
    selectedPlatform = platform
    currentPartition = null
    playerFullscreen = false
    currentStreamer = null
    if (currentScreen == Screen.Search) {
      platformSwitchLoading = false
      return
    }
    val useSimpleCache = isSimpleMode(platform) && subscribedPartitions.any { it.platform == platform }
    val cacheKey = if (useSimpleCache) "simple:${platform.name}" else "catalog:${platform.name}"
    val hasWarmCache = getCatalogSnapshot(cacheKey) != null
    platformSwitchLoading = !hasWarmCache
    currentScreen = Screen.Platform
  }

  fun openPlayer(
    streamer: Streamer,
    partition: SubscribedPartition? = null,
    playlist: List<Streamer> = emptyList(),
  ) {
    if (currentScreen != Screen.Player) {
      playerReturnScreen = currentScreen
    }
    lastFocusedStreamerKey = streamerKey(streamer)
    currentStreamer = streamer
    currentPartition = partition ?: currentPartition
    val dedupedPlaylist = playlist.distinctBy { streamerKey(it) }
    if (dedupedPlaylist.isNotEmpty()) {
      val live = dedupedPlaylist.filter { it.isLive }
      val key = streamerKey(streamer)
      playerPlaylist = when {
        live.isEmpty() -> listOf(streamer)
        live.any { streamerKey(it) == key } -> live
        else -> listOf(streamer) + live
      }
    } else {
      playerPlaylist = listOf(streamer)
    }
    currentScreen = Screen.Player
    playerFullscreen = false
  }

  fun switchChannelInPlayer(streamer: Streamer) {
    lastFocusedStreamerKey = streamerKey(streamer)
    currentStreamer = streamer
  }

  fun openSearch() {
    if (currentScreen != Screen.Search) {
      searchReturnScreen = if (currentScreen == Screen.Player) (playerReturnScreen ?: Screen.Home) else currentScreen
    }
    currentScreen = Screen.Search
  }

  fun openSync() {
    currentScreen = Screen.Sync
  }

  fun openSettings() {
    currentScreen = Screen.Settings
  }

  fun back() {
    when (currentScreen) {
      Screen.Home -> Unit
      Screen.Platform -> {
        platformSwitchLoading = false
        currentScreen = Screen.Home
      }
      Screen.Player -> {
        currentScreen = playerReturnScreen ?: Screen.Home
        playerReturnScreen = null
        playerPlaylist = emptyList()
        currentStreamer = null
        playerFullscreen = false
        platformSwitchLoading = false
      }
      Screen.Search -> {
        currentScreen = searchReturnScreen ?: Screen.Home
        searchReturnScreen = null
      }
      Screen.Sync, Screen.Settings -> currentScreen = Screen.Home
    }
  }
}

enum class ThemeMode { System, Light, Dark }

enum class Screen { Home, Platform, Player, Search, Sync, Settings }

@Composable
fun rememberAppState(
  repo: CatTvRepository = FakeCatTvRepository(),
  subscriptionStore: SubscriptionStore = InMemorySubscriptionStore,
): AppState {
  return remember(repo, subscriptionStore) { AppState(repo = repo, subscriptionStore = subscriptionStore) }
}
