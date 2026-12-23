package cattv.state

import kotlin.test.*

class LocalHistoryMigrationTest {
  private val old = mutableMapOf(
    "recently_watched" to "rooms", "search_history" to "old",
    "search_history_corrupt_backup" to "backup", "followed_streamers" to "untouched",
  )

  @Test fun failedCopyKeepsOriginal() {
    assertFalse(migrateLocalHistory(old, { false }, { false }, { fail("must not remove originals") }))
    assertEquals(4, old.size)
  }

  @Test fun retryAfterInterruptedCleanupPreservesNewerLocalData() {
    val local = mutableMapOf<String, String>()
    assertFalse(migrateLocalHistory(old, local::containsKey, { local.putAll(it); true }, { false }))
    local["search_history"] = "new"
    assertTrue(migrateLocalHistory(old, local::containsKey, { fail("already copied") }, { old.keys.removeAll(it) }))
    assertEquals("new", local["search_history"])
    assertEquals("rooms", local["recently_watched"])
    assertEquals("backup", local["search_history_corrupt_backup"])
    assertEquals(mapOf("followed_streamers" to "untouched"), old.toMap())
  }
}
