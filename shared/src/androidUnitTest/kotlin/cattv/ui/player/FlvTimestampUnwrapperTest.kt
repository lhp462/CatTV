package cattv.ui.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FlvTimestampUnwrapperTest {
  @Test
  fun handles32BitRolloverAndLatePacketWithoutCorruptingEpoch() {
    val u = FlvTimestampUnwrapper()
    val t1 = u.unwrap(0xFFFF_FFE0L, isVideo = true)
    val t2 = u.unwrap(0x0000_0020L, isVideo = true)
    assertEquals(0x1_0000_0020L, t2)
    assertTrue(t2 > t1)

    // Late packet from right before rollover must stay in previous epoch without double rollover.
    val late = u.unwrap(0xFFFF_FFF0L, isVideo = true)
    assertEquals(0xFFFF_FFF0L, late)

    // Next normal packet continues cleanly in rolled-over epoch.
    val t3 = u.unwrap(0x0000_0040L, isVideo = true)
    assertEquals(0x1_0000_0040L, t3)
  }

  @Test
  fun ignoresIsolatedZeroTimestampOutlier() {
    val u = FlvTimestampUnwrapper()
    assertEquals(60_000L, u.unwrap(60_000L, isVideo = true))
    assertEquals(60_033L, u.unwrap(60_033L, isVideo = true))

    // Isolated synthetic ts=0 tag gets a tentative monotonic timestamp without shifting epoch permanently.
    val outlier = u.unwrap(0L, isVideo = true)
    assertEquals(60_053L, outlier)

    // Following normal tag resumes original stream clock cleanly.
    val next = u.unwrap(60_066L, isVideo = true)
    assertEquals(60_066L, next)
  }

  @Test
  fun commitsGenuineBackwardsResetAndAlignsSiblingTrack() {
    val u = FlvTimestampUnwrapper()
    assertEquals(120_000L, u.unwrap(120_000L, isVideo = true))
    assertEquals(120_000L, u.unwrap(120_000L, isVideo = false))

    // Video resets to raw=100ms (2 consecutive tags confirm genuine encoder reset).
    val v1 = u.unwrap(100L, isVideo = true)
    assertEquals(120_020L, v1)
    val v2 = u.unwrap(133L, isVideo = true)
    assertEquals(120_053L, v2)

    // Audio resets to raw=120ms and immediately aligns to video's committed reset anchor!
    val a1 = u.unwrap(120L, isVideo = false)
    assertEquals(120_040L, a1)
  }

  @Test
  fun reanchorTrackFixesStartupSkew() {
    val u = FlvTimestampUnwrapper()
    assertEquals(0L, u.unwrap(0L, isVideo = false))
    u.reanchorTrack(isVideo = true, rawMs = 3_600_000L, desiredUnwrappedMs = 0L)
    assertEquals(33L, u.unwrap(3_600_033L, isVideo = true))
  }

  @Test
  fun handlesSecondBackwardsResetAfterThirtyMinutesWithSiblingArrivingFirst() {
    val u = FlvTimestampUnwrapper()
    assertEquals(120_000L, u.unwrap(120_000L, isVideo = true))
    assertEquals(120_000L, u.unwrap(120_000L, isVideo = false))

    // Reset #1: video arrives first and commits; audio aligns via one-shot handshake.
    assertEquals(120_020L, u.unwrap(100L, isVideo = true))
    assertEquals(120_053L, u.unwrap(133L, isVideo = true))
    assertEquals(120_040L, u.unwrap(120L, isVideo = false))

    // Advance 30 minutes on both tracks.
    val v30m = u.unwrap(1_800_133L, isVideo = true)
    val a30m = u.unwrap(1_800_120L, isVideo = false)
    assertEquals(1_920_053L, v30m)
    assertEquals(1_920_040L, a30m)

    // Reset #2: sibling (audio) arrives first at raw=100ms — must NOT match stale Reset #1!
    val aReset1 = u.unwrap(100L, isVideo = false)
    assertEquals(1_920_073L, aReset1)
    assertTrue(aReset1 > a30m)

    val aReset2 = u.unwrap(121L, isVideo = false)
    assertEquals(1_920_094L, aReset2)

    // Video aligns immediately to Reset #2's anchor.
    val vReset1 = u.unwrap(133L, isVideo = true)
    assertEquals(1_920_106L, vReset1)
    assertTrue(vReset1 > v30m)
  }

  @Test
  fun postResetIsolatedZeroOutlierOnSiblingDoesNotJumpBackToResetOne() {
    // Case 1: One-shot handshake consumed after Reset #1, then isolated ts=0 outlier arrives on sibling
    // even inside the 10-second freshness window.
    val u1 = FlvTimestampUnwrapper()
    assertEquals(120_000L, u1.unwrap(120_000L, isVideo = true))
    assertEquals(120_000L, u1.unwrap(120_000L, isVideo = false))

    // Reset #1 to raw=4_000ms (so ts=0 is within +-5_000ms of Reset #1 raw!).
    assertEquals(120_020L, u1.unwrap(4_000L, isVideo = true))
    assertEquals(120_053L, u1.unwrap(4_033L, isVideo = true))
    assertEquals(120_040L, u1.unwrap(4_020L, isVideo = false))

    // Advance 6.5s (still within 10s of Reset #1 anchor=120_020ms).
    assertEquals(126_553L, u1.unwrap(10_533L, isVideo = true))
    assertEquals(126_540L, u1.unwrap(10_520L, isVideo = false))

    // Isolated ts=0 outlier on audio must NOT jump back to Reset #1 (116_020ms).
    val outlier1 = u1.unwrap(0L, isVideo = false)
    assertEquals(126_573L, outlier1)
    assertEquals(126_561L, u1.unwrap(10_541L, isVideo = false))

    // Case 2: Unconsumed Reset #1 expires after the 10-second freshness window.
    val u2 = FlvTimestampUnwrapper()
    assertEquals(120_000L, u2.unwrap(120_000L, isVideo = true))
    assertEquals(120_000L, u2.unwrap(120_000L, isVideo = false))
    assertEquals(120_020L, u2.unwrap(100L, isVideo = true))
    assertEquals(120_053L, u2.unwrap(133L, isVideo = true))
    assertEquals(135_053L, u2.unwrap(15_133L, isVideo = true))

    // Isolated ts=0 outlier on audio 15s later must NOT match stale Reset #1 (119_920ms).
    val outlier2 = u2.unwrap(0L, isVideo = false)
    assertEquals(135_073L, outlier2)
    assertEquals(120_021L, u2.unwrap(120_021L, isVideo = false))
  }

  @Test
  fun reanchorTrackClearsPoisonedMaxUnwrappedAndHandlesNegativeEpochRollover() {
    // Part 1: reanchorTrack recomputes maxUnwrappedMs so initial CDN uptime never poisons later ts=0 outliers.
    val u1 = FlvTimestampUnwrapper()
    assertEquals(0L, u1.unwrap(0L, isVideo = false))
    assertEquals(21L, u1.unwrap(21L, isVideo = false))
    assertEquals(3_600_000L, u1.unwrap(3_600_000L, isVideo = true))

    u1.reanchorTrack(isVideo = true, rawMs = 3_600_000L, desiredUnwrappedMs = 41L)
    assertEquals(41L - 3_600_000L, u1.currentEpochOffsetMs(isVideo = true))
    assertEquals(74L, u1.unwrap(3_600_033L, isVideo = true))

    // Isolated ts=0 outlier gets tentative anchor ~94ms, NOT poisoned 3_600_020ms.
    assertEquals(94L, u1.unwrap(0L, isVideo = true))
    assertEquals(107L, u1.unwrap(3_600_066L, isVideo = true))

    // Part 2: reanchorTrack with negative epochOffsetMs near 32-bit max handles rollover + late packet without double rollover.
    val u2 = FlvTimestampUnwrapper()
    u2.reanchorTrack(isVideo = true, rawMs = 0xFFFF_FFE0L, desiredUnwrappedMs = 0L)

    // Rollover wraps forward cleanly (epochOffsetMs becomes +32L, still < 2^32).
    assertEquals(64L, u2.unwrap(0x0000_0020L, isVideo = true))

    // Late pre-rollover interleaved packet must map to previous epoch (16ms), NOT corrupt lastRawMs.
    assertEquals(16L, u2.unwrap(0xFFFF_FFF0L, isVideo = true))

    // Subsequent post-rollover packet continues at 96ms without triggering a double rollover.
    assertEquals(96L, u2.unwrap(0x0000_0040L, isVideo = true))
  }

  @Test
  fun validatesLengthPrefixedNalStreamWithTrailingZeroPadding() {
    // 1 valid 4-byte-prefixed NAL of length 3 + 4 trailing zero padding bytes
    val validPadded = byteArrayOf(
      0, 0, 0, 3, 0x65, 0x01, 0x02,
      0, 0, 0, 0,
    )
    assertTrue(isValidLengthPrefixedNalStream(validPadded, 0, validPadded.size, 4))

    // Truncated NAL payload should fail
    val truncated = byteArrayOf(0, 0, 0, 10, 0x65, 0x01)
    assertFalse(isValidLengthPrefixedNalStream(truncated, 0, truncated.size, 4))

    // Leading zero-length NAL with no prior valid NAL should fail
    val allZero = ByteArray(8)
    assertFalse(isValidLengthPrefixedNalStream(allZero, 0, allZero.size, 4))
  }
}
