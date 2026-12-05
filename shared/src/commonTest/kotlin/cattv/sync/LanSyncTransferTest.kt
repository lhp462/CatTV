package cattv.sync

import cattv.repo.fake.FakeCatTvRepository
import cattv.state.AppState
import cattv.state.InMemorySubscriptionStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest

class LanSyncTransferTest {
  @Test
  fun normalizeImportTargetAcceptsPrivateLanAddressesOnly() {
    val (base1, tok1) = normalizeImportTarget("192.168.1.8", "123456")
    assertEquals("http://192.168.1.8:$LAN_SYNC_FIXED_PORT", base1)
    assertEquals("123456", tok1)

    val (base2, tok2) = normalizeImportTarget("http://10.0.0.5:8765/cattv-sync?token=654321", "000000")
    assertEquals("http://10.0.0.5:8765", base2)
    assertEquals("654321", tok2)

    val (base3, _) = normalizeImportTarget("172.16.4.9:38999", "111222")
    assertEquals("http://172.16.4.9:38999", base3)

    val (base4, _) = normalizeImportTarget("[fd12::1]:38999", "111222")
    assertEquals("http://[fd12::1]:38999", base4)
  }

  @Test
  fun normalizeImportTargetRejectsSsrfTargets() {
    val blocked = listOf(
      "http://127.0.0.1:38999",
      "http://localhost:38999",
      "http://[::1]:38999",
      "http://169.254.169.254/latest/meta-data",
      "http://8.8.8.8:38999",
      "https://evil.example.com/cattv-sync",
      "file:///etc/passwd",
      "ftp://192.168.1.8:21",
    )
    for (target in blocked) {
      assertFailsWith<IllegalArgumentException>("should reject $target") {
        normalizeImportTarget(target, "123456")
      }
    }
  }

  @Test
  fun importSanitizesFieldsAndValidatesProtocolVersion() = runTest {
    val appState = AppState(repo = FakeCatTvRepository(), subscriptionStore = InMemorySubscriptionStore)
    val badPayload = LanSyncPayload(
      kind = "other-app",
      version = 99,
      exportedAt = "2026-01-01T00:00:00Z",
      source = LanSyncSource(client = "test"),
      entries = emptyMap(),
    )
    assertFailsWith<IllegalArgumentException> {
      applyIncrementalLanSyncImport(appState, badPayload)
    }

    val payload = LanSyncPayload(
      kind = LAN_SYNC_KIND,
      version = LAN_SYNC_VERSION,
      exportedAt = "2026-01-01T00:00:00Z",
      source = LanSyncSource(client = "mobile"),
      entries = mapOf(
        "followedStreamers" to """
          [
            {
              "id": "1001/../evil",
              "platform": "DOUYU",
              "nickname": "主播A\r\n注入",
              "avatarUrl": "javascript:alert(1)",
              "roomTitle": "标题",
              "currentRoomId": "1001",
              "liveStatus": "LIVE"
            }
          ]
        """.trimIndent(),
      ),
    )
    val res = applyIncrementalLanSyncImport(appState, payload)
    assertEquals(1, res.addedFollowedStreamers)
    val imported = appState.followedStreamers.first { it.roomId == "1001" }
    assertNull(imported.avatarUrl)
    assertEquals("主播A  注入", imported.name)
  }
}
