package cattv.ui.screens

import androidx.compose.foundation.lazy.grid.LazyGridState
import cattv.model.Platform
import cattv.model.Streamer
import cattv.repo.PagedResult
import cattv.repo.fake.FakeCatTvRepository
import cattv.state.AppState
import cattv.state.InMemorySubscriptionStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CatalogFeedControllerTest {
  private val app = AppState(FakeCatTvRepository(), InMemorySubscriptionStore)
  private fun CoroutineScope.feed(offset: Boolean = false, key: String = "test") = CatalogFeedController(
    app, key, 1, app.getCatalogSnapshot(key), LazyGridState(), this, offset,
  )
  private fun page(number: Int, size: Int = 20) = PagedResult((1..size).map {
    Streamer(Platform.Huya, ((number - 1) * size + it).toString(), "主播", "直播", "")
  })

  @Test fun restoreDeepPageWithoutSkippingRooms() = runBlocking {
    val original = feed()
    repeat(8) { i -> original.loadPage(i == 0, "a", "b") { p, _, _ -> page(p) }!!.join() }
    app.updateCatalogScrollPosition("test", 145, 11)
    val restored = feed()
    assertEquals(145, restored.initialSnapshot!!.firstVisibleIndex)
    assertEquals(160, restored.rooms.size)
    restored.loadPage(false, "a", "b") { p, _, _ -> page(p) }!!.join()
    assertEquals((1..180).map { it.toString() }, restored.rooms.map { it.roomId })
  }

  @Test fun appendFailureRetriesSameCursor() = runBlocking {
    val f = feed(true)
    f.loadPage(true, "a", "b") { _, _, _ -> page(1) }!!.join()
    val token = f.msToken
    f.loadPage(false, "a", "b") { _, _, _ -> error("timeout") }!!.join()
    assertEquals(FeedFailure.Append, f.failure)
    assertFalse(f.canAppend)
    assertTrue(f.hasMore)
    assertEquals(2, f.page)
    assertEquals(20, f.offset)
    val restored = feed(true)
    assertEquals(token, restored.msToken)
    f.loadPage(false, "a", "b") { p, _, _ -> page(p) }!!.join()
    assertNull(f.failure)
    assertEquals(40, f.rooms.size)
  }

  @Test fun failedRefreshPreservesSnapshotAndCursor() = runBlocking {
    val f = feed(true)
    f.loadPage(true, "a", "b") { _, _, _ -> page(1) }!!.join()
    val before = app.getCatalogSnapshot("test")
    val gate = CompletableDeferred<Unit>()
    val job = f.loadPage(true, "a", "b", isRefresh = true) { _, _, _ -> gate.await(); error("offline") }!!
    assertTrue(f.refreshing)
    assertFalse(f.loading)
    assertEquals(20, f.rooms.size)
    assertNull(f.loadPage(false, "a", "b") { _, _, _ -> page(2) })
    gate.complete(Unit)
    job.join()
    assertEquals(FeedFailure.Refresh, f.failure)
    assertEquals(before, app.getCatalogSnapshot("test"))
    assertEquals(before!!.rooms, f.rooms)
    assertEquals(20, f.offset)
    assertEquals(before.msToken, f.msToken)
    assertTrue(f.canAppend)
    f.loadPage(false, "a", "b") { p, _, _ -> page(p) }!!.join()
    assertEquals(page(1).items + page(2).items, f.rooms)
    assertNull(f.failure)
  }

  @Test fun emptyResponseClearsObsoleteSnapshot() = runBlocking {
    val f = feed()
    f.loadPage(true, "a", "b") { _, _, _ -> page(1) }!!.join()
    f.loadPage(true, "a", "b", isRefresh = true) { _, _, _ -> PagedResult(emptyList()) }!!.join()
    assertNull(f.failure)
    assertNull(app.getCatalogSnapshot("test"))
    assertFalse(f.hasMore)
  }

  @Test fun resetCancelsOlderGenerationAndDeduplicates() = runBlocking {
    val f = feed()
    val wait = CompletableDeferred<Unit>()
    val old = f.loadPage(true, "old", "b") { _, _, _ -> wait.await(); page(2) }!!
    f.loadPage(true, "new", "b") { _, _, _ -> PagedResult(page(1).items + page(1).items, hasMore = false) }!!.join()
    assertTrue(old.isCancelled)
    assertEquals(page(1).items, f.rooms)
    assertFalse(f.hasMore)
    assertEquals("new", app.getCatalogSnapshot("test")!!.primaryKey)
  }

  @Test fun oversizedFeedDoesNotEvictOtherPlatforms() = runBlocking {
    feed().loadPage(true, "a", "b") { _, _, _ -> page(1) }!!.join()
    feed(key = "huge").loadPage(true, "a", "b") { _, _, _ -> page(1, 1600) }!!.join()
    assertNotNull(app.getCatalogSnapshot("test"))
    assertNull(app.getCatalogSnapshot("huge"))
  }

  @Test fun cacheEvictsWholeLeastRecentlyUsedFeeds() = runBlocking {
    repeat(3) { n -> feed(key = "$n").loadPage(true, "a", "b") { _, _, _ -> page(1, 480) }!!.join() }
    assertNotNull(app.getCatalogSnapshot("0"))
    feed(key = "3").loadPage(true, "a", "b") { _, _, _ -> page(1, 50) }!!.join()
    assertNull(app.getCatalogSnapshot("1"))
    assertEquals(480, app.getCatalogSnapshot("0")!!.rooms.size)
  }
}
