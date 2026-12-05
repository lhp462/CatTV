package cattv.ui.player

/**
 * Per-track 32-bit unsigned FLV timestamp unwrapper shared by [SeamlessFlvRelayDataSource] and
 * [HevcFlvExtractor].
 *
 * Guarantees:
 * - Tracks video and audio raw clocks independently so trailing pre-rollover or pre-reset interleaved
 *   packets from the sibling track never contaminate the shared epoch or amplify jumps by stream uptime.
 * - Requires 2 consecutive tags in a new backwards-reset epoch before committing a permanent epoch
 *   shift, preventing isolated synthetic `ts=0` outlier tags from freezing playback.
 * - Coordinates sibling track resets within a short window so audio/video stay tightly lip-synced
 *   across genuine mid-stream encoder resets.
 */
internal class FlvTimestampUnwrapper(
  private val backwardsResetThresholdMs: Long = 10_000L,
  private val onLog: ((String) -> Unit)? = null,
) {
  private class TrackClock {
    var hasLast: Boolean = false
    var lastRawMs: Long = 0L
    var epochOffsetMs: Long = 0L
    var lastUnwrappedMs: Long = 0L
    var rolloverCount: Int = 0
    var hasPendingReset: Boolean = false
    var pendingResetRawMs: Long = 0L
    var pendingResetAnchorMs: Long = 0L

    fun reset() {
      hasLast = false
      lastRawMs = 0L
      epochOffsetMs = 0L
      lastUnwrappedMs = 0L
      rolloverCount = 0
      hasPendingReset = false
      pendingResetRawMs = 0L
      pendingResetAnchorMs = 0L
    }
  }

  private val videoClock = TrackClock()
  private val audioClock = TrackClock()
  private var maxUnwrappedMs: Long = 0L
  private var lastCommittedResetAnchorMs: Long = Long.MIN_VALUE
  private var lastCommittedResetRawMs: Long = Long.MIN_VALUE
  private var lastCommittedResetTrackIsVideo: Boolean = false

  fun reset() {
    videoClock.reset()
    audioClock.reset()
    maxUnwrappedMs = 0L
    lastCommittedResetAnchorMs = Long.MIN_VALUE
    lastCommittedResetRawMs = Long.MIN_VALUE
    lastCommittedResetTrackIsVideo = false
  }

  fun unwrap(rawMs: Long, isVideo: Boolean): Long {
    val clock = if (isVideo) videoClock else audioClock
    val unwrapped: Long

    if (!clock.hasLast) {
      clock.hasLast = true
      clock.lastRawMs = rawMs
      unwrapped = rawMs + clock.epochOffsetMs
    } else if (clock.lastRawMs >= 0xF0000000L && rawMs <= 0x0FFFFFFFL) {
      // Standard 32-bit unsigned rollover (~49.7 days).
      clock.hasPendingReset = false
      clock.rolloverCount += 1
      clock.epochOffsetMs += 0x1_0000_0000L
      clock.lastRawMs = rawMs
      unwrapped = rawMs + clock.epochOffsetMs
      onLog?.invoke("unwrapped 32-bit FLV rollover (video=$isVideo) raw=$rawMs")
    } else if (clock.rolloverCount > 0 && clock.lastRawMs <= 0x0FFFFFFFL && rawMs >= 0xF0000000L) {
      // Late packet from just before the rollover on this track.
      unwrapped = rawMs + (clock.epochOffsetMs - 0x1_0000_0000L)
    } else if (rawMs < clock.lastRawMs - backwardsResetThresholdMs) {
      // Potential mid-stream backwards reset. If the sibling track already committed a reset near this
      // raw timestamp within a short freshness window, align immediately to preserve A/V sync.
      val siblingRecentlyReset = lastCommittedResetAnchorMs != Long.MIN_VALUE &&
        lastCommittedResetTrackIsVideo != isVideo &&
        kotlin.math.abs(maxUnwrappedMs - lastCommittedResetAnchorMs) <= 10_000L &&
        kotlin.math.abs(rawMs - lastCommittedResetRawMs) <= 5_000L

      if (siblingRecentlyReset) {
        val anchorMs = lastCommittedResetAnchorMs
        val baseRaw = lastCommittedResetRawMs
        lastCommittedResetAnchorMs = Long.MIN_VALUE
        lastCommittedResetRawMs = Long.MIN_VALUE
        clock.hasPendingReset = false
        clock.rolloverCount = 0
        clock.epochOffsetMs = anchorMs - baseRaw
        clock.lastRawMs = rawMs
        unwrapped = rawMs + clock.epochOffsetMs
        onLog?.invoke("aligned sibling FLV reset (video=$isVideo) raw=$rawMs anchorMs=$anchorMs")
      } else if (
        clock.hasPendingReset &&
        rawMs >= clock.pendingResetRawMs - 1_000L &&
        rawMs <= clock.pendingResetRawMs + 5_000L
      ) {
        // Second consecutive tag in the new reset epoch: commit the epoch shift permanently.
        val anchorMs = clock.pendingResetAnchorMs
        val baseRaw = clock.pendingResetRawMs
        clock.hasPendingReset = false
        clock.rolloverCount = 0
        clock.epochOffsetMs = anchorMs - baseRaw
        clock.lastRawMs = rawMs
        unwrapped = rawMs + clock.epochOffsetMs
        lastCommittedResetAnchorMs = anchorMs
        lastCommittedResetRawMs = baseRaw
        lastCommittedResetTrackIsVideo = isVideo
        onLog?.invoke("committed FLV backwards reset (video=$isVideo) raw=$rawMs anchorMs=$anchorMs")
      } else {
        // First tag showing a backwards jump: hold tentative anchor without shifting epoch yet,
        // so an isolated synthetic ts=0 packet never corrupts subsequent frames.
        val tentativeAnchor = maxOf(maxUnwrappedMs, clock.lastUnwrappedMs) + 20L
        clock.hasPendingReset = true
        clock.pendingResetRawMs = rawMs
        clock.pendingResetAnchorMs = tentativeAnchor
        unwrapped = tentativeAnchor
      }
    } else {
      // Normal progression (or minor B-frame / reorder jitter); cancel any unconfirmed reset outlier.
      clock.hasPendingReset = false
      clock.lastRawMs = rawMs
      unwrapped = rawMs + clock.epochOffsetMs
    }

    clock.lastUnwrappedMs = unwrapped
    if (unwrapped > maxUnwrappedMs) {
      maxUnwrappedMs = unwrapped
    }
    return unwrapped
  }

  fun currentEpochOffsetMs(isVideo: Boolean): Long =
    (if (isVideo) videoClock else audioClock).epochOffsetMs

  /**
   * Re-anchors a single track's epoch (e.g. when initial audio starts at 0ms while the first video
   * keyframe carries CDN uptime T > 10s), avoiding dragging the sibling track negative.
   */
  fun reanchorTrack(isVideo: Boolean, rawMs: Long, desiredUnwrappedMs: Long) {
    val clock = if (isVideo) videoClock else audioClock
    clock.hasLast = true
    clock.hasPendingReset = false
    clock.rolloverCount = 0
    clock.epochOffsetMs = desiredUnwrappedMs - rawMs
    clock.lastRawMs = rawMs
    clock.lastUnwrappedMs = desiredUnwrappedMs
    maxUnwrappedMs = maxOf(
      0L,
      if (videoClock.hasLast) videoClock.lastUnwrappedMs else 0L,
      if (audioClock.hasLast) audioClock.lastUnwrappedMs else 0L,
    )
  }
}

internal fun isValidLengthPrefixedNalStream(
  buf: ByteArray,
  start: Int,
  end: Int,
  nalLengthSize: Int,
): Boolean {
  if (nalLengthSize !in 1..4) return false
  var pos = start
  var nalCount = 0
  while (pos + nalLengthSize <= end) {
    var nalLen = 0
    for (i in 0 until nalLengthSize) {
      nalLen = (nalLen shl 8) or (buf[pos + i].toInt() and 0xFF)
    }
    if (nalLen == 0) {
      // Trailing zero padding bytes after at least one valid NAL unit are common in live FLV muxers.
      if (nalCount > 0 && allBytesZero(buf, pos, end)) return true
      return false
    }
    if (nalLen < 0 || nalLen > end - pos - nalLengthSize) return false
    pos += nalLengthSize + nalLen
    nalCount += 1
  }
  if (nalCount == 0) return false
  return pos == end || allBytesZero(buf, pos, end)
}

private fun allBytesZero(buf: ByteArray, from: Int, to: Int): Boolean {
  for (i in from until to) {
    if (buf[i].toInt() != 0) return false
  }
  return true
}

internal fun byteSliceEquals(expected: ByteArray?, buf: ByteArray, offset: Int, length: Int): Boolean {
  if (expected == null || expected.size != length) return false
  for (i in 0 until length) {
    if (expected[i] != buf[offset + i]) return false
  }
  return true
}
