package cattv.net

import android.net.Uri
import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * Lightweight process-wide CDN / edge-host health scorer.
 *
 * Tracks recent TTFB latency and stall/error penalties with exponential decay (3-minute half-life)
 * so stream resolvers automatically deprioritize congested or stalling CDN nodes and prefer fast,
 * healthy edge servers without adding active network probes.
 */
internal object CdnHealthTracker {
  private const val HALF_LIFE_MS = 180_000.0
  private val LN2 = ln(2.0)
  private const val MAX_ENTRIES = 96

  private data class NodeStats(
    val emaTtfbMs: Double,
    val errorScore: Double,
    val updatedAtElapsedMs: Long,
  )

  private data class CdnTagBinding(
    val tag: String,
    val boundAtElapsedMs: Long,
  )

  private val statsByKey = ConcurrentHashMap<String, NodeStats>()
  private val hostToCdnTag = ConcurrentHashMap<String, CdnTagBinding>()
  private val trimmingStats = AtomicBoolean(false)
  private val trimmingBindings = AtomicBoolean(false)

  /** Allows deterministic JVM unit tests to override the monotonic clock without Android framework mocks. */
  @Volatile internal var clockElapsedMsProvider: () -> Long = { SystemClock.elapsedRealtime() }

  internal fun clearForTests() {
    statsByKey.clear()
    hostToCdnTag.clear()
  }

  fun hostKeyOf(url: String): String? {
    val parsed = runCatching { Uri.parse(url).host?.trim()?.lowercase() }.getOrNull()?.takeIf { it.isNotEmpty() }
    if (parsed != null) return parsed
    // Fallback parser for pure JVM unit tests where android.net.Uri is stubbed.
    return runCatching { java.net.URI(url).host?.trim()?.lowercase() }.getOrNull()?.takeIf { it.isNotEmpty() }
  }

  /** Associates a resolved stream URL's host with a logical platform CDN tag (e.g. `"douyu:ws-h5"`). */
  fun bindUrlToCdnTag(url: String, cdnTag: String) {
    val host = hostKeyOf(url) ?: return
    val tag = cdnTag.trim().lowercase()
    if (tag.isEmpty()) return
    val now = clockElapsedMsProvider()
    hostToCdnTag[host] = CdnTagBinding(tag = tag, boundAtElapsedMs = now)
    trimBindingsIfOversized(now)
  }

  fun recordSuccess(url: String, ttfbMs: Long) {
    val host = hostKeyOf(url) ?: return
    val clampedTtfb = ttfbMs.coerceIn(10L, 10_000L).toDouble()
    updateSuccessKey(host, clampedTtfb)
    hostToCdnTag[host]?.tag?.let { tag -> updateSuccessKey(tag, clampedTtfb) }
  }

  fun recordFailure(url: String, isStallTimeout: Boolean = false) {
    val host = hostKeyOf(url) ?: return
    val weight = if (isStallTimeout) 42.0 else 30.0
    updateFailureKey(host, weight)
    hostToCdnTag[host]?.tag?.let { tag -> updateFailureKey(tag, weight) }
  }

  private fun decayFactor(ageMs: Long): Double {
    return exp(-LN2 * ageMs.coerceAtLeast(0L).toDouble() / HALF_LIFE_MS)
  }

  /**
   * Returns a live health adjustment score (lower is healthier), or `null` if [rawKey] has no recorded samples.
   */
  fun scoreAdjustmentForKeyOrNull(rawKey: String): Int? {
    val key = rawKey.trim().lowercase()
    if (key.isEmpty()) return null
    val entry = statsByKey[key] ?: return null
    val now = clockElapsedMsProvider()
    val ageMs = (now - entry.updatedAtElapsedMs).coerceAtLeast(0L)
    val decay = decayFactor(ageMs)
    val decayedError = entry.errorScore * decay
    val ttfbScore = when {
      entry.emaTtfbMs <= 0.0 -> 0.0
      entry.emaTtfbMs < 240.0 -> -6.0 * decay
      entry.emaTtfbMs < 550.0 -> 0.0
      else -> (((entry.emaTtfbMs - 550.0) / 45.0).coerceAtMost(28.0)) * decay
    }
    return (decayedError + ttfbScore).roundToInt().coerceIn(-8, 140)
  }

  fun scoreAdjustmentForKey(rawKey: String): Int = scoreAdjustmentForKeyOrNull(rawKey) ?: 0

  fun scoreAdjustmentForUrlOrNull(url: String): Int? {
    val host = hostKeyOf(url) ?: return null
    return scoreAdjustmentForKeyOrNull(host)
  }

  fun scoreAdjustmentForUrl(url: String): Int = scoreAdjustmentForUrlOrNull(url) ?: 0

  private fun updateSuccessKey(key: String, ttfbMs: Double) {
    val now = clockElapsedMsProvider()
    trimStatsIfOversized(now)
    statsByKey.compute(key) { _, prev ->
      if (prev == null) {
        NodeStats(emaTtfbMs = ttfbMs, errorScore = 0.0, updatedAtElapsedMs = now)
      } else {
        val decay = decayFactor(now - prev.updatedAtElapsedMs)
        // Decay historical TTFB weight with age so an hours-old latency spike cannot resurrect on a fast sample.
        val prevWeight = 0.65 * decay
        val nextTtfb = if (prev.emaTtfbMs <= 0.0) {
          ttfbMs
        } else {
          prev.emaTtfbMs * prevWeight + ttfbMs * (1.0 - prevWeight)
        }
        val nextErr = (prev.errorScore * decay * 0.55).coerceAtLeast(0.0)
        NodeStats(emaTtfbMs = nextTtfb, errorScore = nextErr, updatedAtElapsedMs = now)
      }
    }
  }

  private fun updateFailureKey(key: String, weight: Double) {
    val now = clockElapsedMsProvider()
    trimStatsIfOversized(now)
    statsByKey.compute(key) { _, prev ->
      if (prev == null) {
        NodeStats(emaTtfbMs = 0.0, errorScore = weight, updatedAtElapsedMs = now)
      } else {
        val decay = decayFactor(now - prev.updatedAtElapsedMs)
        val nextErr = (prev.errorScore * decay + weight).coerceAtMost(130.0)
        // Reset EMA TTFB on failure so slow hosts cannot decay into a fake fast-node (<240ms) discount
        // and failing nodes never retain a fast-TTFB bonus.
        NodeStats(emaTtfbMs = 0.0, errorScore = nextErr, updatedAtElapsedMs = now)
      }
    }
  }

  private fun trimStatsIfOversized(now: Long) {
    if (statsByKey.size <= MAX_ENTRIES) return
    if (!trimmingStats.compareAndSet(false, true)) return
    try {
      val cutoff = now - 10 * 60_000L
      statsByKey.entries.removeIf { it.value.updatedAtElapsedMs < cutoff }
      if (statsByKey.size <= MAX_ENTRIES) return
      val targetSize = (MAX_ENTRIES * 3) / 4
      val toRemove = (statsByKey.size - targetSize).coerceAtLeast(1)
      statsByKey.entries
        .sortedBy { it.value.updatedAtElapsedMs }
        .take(toRemove)
        .forEach { statsByKey.remove(it.key, it.value) }
    } finally {
      trimmingStats.set(false)
    }
  }

  private fun trimBindingsIfOversized(now: Long) {
    if (hostToCdnTag.size <= MAX_ENTRIES) return
    if (!trimmingBindings.compareAndSet(false, true)) return
    try {
      val cutoff = now - 30 * 60_000L
      hostToCdnTag.entries.removeIf { it.value.boundAtElapsedMs < cutoff }
      if (hostToCdnTag.size <= MAX_ENTRIES) return
      val targetSize = (MAX_ENTRIES * 3) / 4
      val toRemove = (hostToCdnTag.size - targetSize).coerceAtLeast(1)
      hostToCdnTag.entries
        .sortedBy { it.value.boundAtElapsedMs }
        .take(toRemove)
        .forEach { hostToCdnTag.remove(it.key, it.value) }
    } finally {
      trimmingBindings.set(false)
    }
  }
}
