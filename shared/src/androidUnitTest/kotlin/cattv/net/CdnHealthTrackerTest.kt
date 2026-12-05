package cattv.net

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class CdnHealthTrackerTest {
  private var fakeNowMs = 1_000L

  @Before
  fun setUp() {
    CdnHealthTracker.clearForTests()
    fakeNowMs = 1_000L
    CdnHealthTracker.clockElapsedMsProvider = { fakeNowMs }
  }

  @After
  fun tearDown() {
    CdnHealthTracker.clearForTests()
  }

  @Test
  fun distinguishesUnseenHostFromZeroScoreHost() {
    val url = "https://edge1.example.com/live/room.flv"
    assertNull(CdnHealthTracker.scoreAdjustmentForUrlOrNull(url))

    CdnHealthTracker.recordSuccess(url, ttfbMs = 350L)
    val seen = CdnHealthTracker.scoreAdjustmentForUrlOrNull(url)
    assertNotNull(seen)
    assertEquals(0, seen)
  }

  @Test
  fun decaysOldLatencySpikeOnSubsequentFastSample() {
    val url = "https://edge2.example.com/live/room.flv"
    // Huge initial spike (4000ms TTFB)
    CdnHealthTracker.recordSuccess(url, ttfbMs = 4_000L)
    val initialScore = CdnHealthTracker.scoreAdjustmentForUrl(url)
    assertTrue("expected positive penalty after slow TTFB, got $initialScore", initialScore > 15)

    // Advance 30 minutes (10 half-lives) and record a fast 120ms sample: old spike must NOT resurrect.
    fakeNowMs += 30 * 60_000L
    CdnHealthTracker.recordSuccess(url, ttfbMs = 120L)
    val recoveredScore = CdnHealthTracker.scoreAdjustmentForUrl(url)
    assertTrue("expected healthy negative score after recovery, got $recoveredScore", recoveredScore <= 0)
  }

  @Test
  fun propagatesHealthToBoundCdnTagAndEvictsWithoutClearingActive() {
    val url = "https://edge3.example.com/live/room.flv"
    CdnHealthTracker.bindUrlToCdnTag(url, "douyu:ws-h5")
    CdnHealthTracker.recordFailure(url, isStallTimeout = true)

    val hostScore = CdnHealthTracker.scoreAdjustmentForUrl(url)
    val tagScore = CdnHealthTracker.scoreAdjustmentForKey("douyu:ws-h5")
    assertTrue(hostScore > 30)
    assertEquals(hostScore, tagScore)

    // Bind 110 other older hosts to trigger eviction while keeping edge3 fresh.
    for (i in 0 until 110) {
      fakeNowMs += 10L
      CdnHealthTracker.bindUrlToCdnTag("https://old-$i.example.com/a.flv", "douyu:old")
    }
    fakeNowMs += 10L
    CdnHealthTracker.bindUrlToCdnTag(url, "douyu:ws-h5")
    CdnHealthTracker.recordFailure(url, isStallTimeout = false)
    assertTrue(CdnHealthTracker.scoreAdjustmentForKey("douyu:ws-h5") > tagScore)
  }

  @Test
  fun slowHostFailureNeverEarnsFastNodeBonus() {
    val slowUrl = "https://slow-fail.example.com/live/room.flv"
    val baselineFailUrl = "https://fresh-fail.example.com/live/room.flv"

    // Slow node starts at 800ms TTFB; 6 minutes (2 half-lives) later it fails.
    // Previously `emaTtfbMs * decay` turned 800ms into 200ms (<240ms) and granted a -6 fast-node bonus.
    CdnHealthTracker.recordSuccess(slowUrl, ttfbMs = 800L)
    fakeNowMs += 6 * 60_000L
    CdnHealthTracker.recordFailure(slowUrl, isStallTimeout = false)
    CdnHealthTracker.recordFailure(baselineFailUrl, isStallTimeout = false)

    val scoreAfterFailure = CdnHealthTracker.scoreAdjustmentForUrl(slowUrl)
    val baselineAfterFailure = CdnHealthTracker.scoreAdjustmentForUrl(baselineFailUrl)
    assertEquals(30, baselineAfterFailure)
    assertEquals(
      "slow host must not receive a fast-node discount immediately on failure",
      baselineAfterFailure,
      scoreAfterFailure,
    )

    // Subsequent slow/moderate success (280ms, above the 240ms fast threshold) must also not inherit
    // a decayed fast EMA from the pre-failure latency.
    fakeNowMs += 1_000L
    CdnHealthTracker.recordSuccess(slowUrl, ttfbMs = 280L)
    CdnHealthTracker.recordSuccess(baselineFailUrl, ttfbMs = 280L)
    val scoreAfterModerateRecovery = CdnHealthTracker.scoreAdjustmentForUrl(slowUrl)
    val baselineAfterModerateRecovery = CdnHealthTracker.scoreAdjustmentForUrl(baselineFailUrl)
    assertEquals(
      "slow host must not retain a fast-node bonus on subsequent non-fast success",
      baselineAfterModerateRecovery,
      scoreAfterModerateRecovery,
    )
    assertTrue("expected non-negative score after failure + non-fast success, got $scoreAfterModerateRecovery", scoreAfterModerateRecovery >= 16)

    // And a genuinely slow follow-up success (700ms) must keep a slow-TTFB penalty rather than a fast bonus.
    val slowUrl2 = "https://slow-fail-2.example.com/live/room.flv"
    CdnHealthTracker.recordSuccess(slowUrl2, ttfbMs = 800L)
    fakeNowMs += 6 * 60_000L
    CdnHealthTracker.recordFailure(slowUrl2, isStallTimeout = false)
    fakeNowMs += 1_000L
    CdnHealthTracker.recordSuccess(slowUrl2, ttfbMs = 700L)
    val scoreAfterSlowRecovery = CdnHealthTracker.scoreAdjustmentForUrl(slowUrl2)
    assertTrue("expected error + slow TTFB penalty (> 16), got $scoreAfterSlowRecovery", scoreAfterSlowRecovery > 16)
  }
}
