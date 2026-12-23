package cattv.ui.screens

import cattv.model.Platform
import cattv.model.Streamer
import cattv.repo.fake.FakeCatTvRepository
import cattv.state.AppState
import cattv.state.InMemorySubscriptionStore
import cattv.state.PerformanceMode
import cattv.state.ViewingPreferences
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFalse
import kotlin.test.assertNull

class HomeFeedTest {
  private val app = AppState(FakeCatTvRepository(), InMemorySubscriptionStore)
  private val rooms = (1..40).map {
    Streamer(if (it <= 20) Platform.Douyu else Platform.Huya, it.toString(), "主播", "标题", "", isLive = it % 2 == 0)
  }

  @Test fun filterAndPinWithoutDuplicatingCards() {
    val f = HomeFeed(rooms, listOf("Douyu:2", "Huya:22"), emptyList(), "Douyu", app::streamerKey)
    assertEquals(1, f.pinned.size)
    assertEquals(9, f.visibleLive.size)
    assertEquals(10, f.visibleOffline.size)
    assertEquals(10, f.liveCounts[Platform.Huya])
    assertEquals(20, f.total[Platform.Douyu])
    assertEquals(40, f.sorted.size)
  }

  @Test fun channelOrderFollowsPinsAndPlatform() {
    val f = HomeFeed(rooms, listOf("Douyu:8", "Huya:22", "Douyu:3"), emptyList(), "Douyu", app::streamerKey)
    assertEquals("8", f.playlist.first().roomId)
    assertTrue(f.playlist.all { it.isLive && it.platform == Platform.Douyu })
    assertEquals(10, f.playlist.distinct().size)
  }

  @Test fun staleHistoryIsRecheckedAndCanBeRemoved() {
    app.recordPlayback(rooms[1])
    val f = HomeFeed(emptyList(), emptyList(), app.recentlyWatched, "recent", app::streamerKey)
    assertFalse(f.visibleLive.single().isLive)
    app.homeFilter = "recent"
    app.removeRecentlyWatched(f.visibleLive.single())
    assertTrue(app.recentlyWatched.isEmpty())
    assertEquals("all", app.homeFilter)
  }

  @Test fun removingLastFavoriteExitsSimpleMode() {
    val p = cattv.state.SubscribedPartition("abc", "demo", app.selectedPlatform)
    app.togglePartition(p)
    app.toggleSimpleModeForSelectedPlatform()
    assertTrue(app.simpleModeForSelectedPlatform)
    app.togglePartition(p)
    app.togglePartition(p)
    assertFalse(app.simpleModeForSelectedPlatform)
  }

  @Test fun localHistoryIsBoundedUniqueAndCanBeDisabled() {
    rooms.forEach(app::recordPlayback)
    app.recordPlayback(rooms[25])
    assertEquals(rooms[25], app.recentlyWatched.first())
    assertEquals(20, app.recentlyWatched.distinct().size)
    app.updatePreferences(app.preferences.copy(rememberViewing = false))
    app.recordPlayback(rooms.first())
    assertTrue(app.recentlyWatched.isEmpty())
  }

  @Test fun searchCacheIsIsolatedByPlatformAndBounded() {
    app.cacheSearch(Platform.Huya, "abc", rooms)
    assertNull(app.cachedSearch(Platform.Douyu, "abc"))
    assertEquals(rooms, app.cachedSearch(Platform.Huya, "abc"))
    repeat(8) { app.cacheSearch(Platform.Huya, "$it", rooms) }
    assertNull(app.cachedSearch(Platform.Huya, "abc"))
  }

  @Test fun performanceOverrideTakesPriority() {
    assertTrue(ViewingPreferences().lightweight(true))
    assertFalse(ViewingPreferences(performance = PerformanceMode.Quality).lightweight(true))
    assertTrue(ViewingPreferences(performance = PerformanceMode.Smooth).lightweight(false))
  }
}
