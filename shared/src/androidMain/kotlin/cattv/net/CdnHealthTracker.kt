package cattv.net

import android.net.Uri
import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap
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

  private val statsByKey = ConcurrentHashMap<String, NodeStats>()
  private val hostToCdnTag = ConcurrentHashMap<String, String>()

  fun hostKeyOf(url: String): String? {
    return runCatching { Uri.parse(url).host?.trim()?.lowercase() }
      .getOrNull()
      ?.takeIf { it.isNotEmpty() }
  }

  /** Associates a resolved stream URL's host with a logical platform CDN tag (e.g. `"douyu:ws-h5"`). */
  fun bindUrlToCdnTag(url: String, cdnTag: String) {
    val host = hostKeyOf(url) ?: return
    val tag = cdnTag.trim().lowercase()
    if (tag.isEmpty()) return
    if (hostToCdnTag.size > MAX_ENTRIES) {
      hostToCdnTag.clear()
    }
    hostToCdnTag[host] = tag
  }

  fun recordSuccess(url: String, ttfbMs: Long) {
    val host = hostKeyOf(url) ?: return
    val clampedTtfb = ttfbMs.coerceIn(10L, 10_000L).toDouble()
    updateSuccessKey(host, clampedTtfb)
    hostToCdnTag[host]?.let { tag -> updateSuccessKey(tag, clampedTtfb) }
  }

  fun recordFailure(url: String, isStallTimeout: Boolean = false) {
    val host = hostKeyOf(url) ?: return
    val weight = if (isStallTimeout) 42.0 else 30.0
    updateFailureKey(host, weight)
    hostToCdnTag[host]?.let { tag -> updateFailureKey(tag, weight) }
  }

  private fun decayFactor(ageMs: Long): Double {
    return exp(-LN2 * ageMs.coerceAtLeast(0L).toDouble() / HALF_LIFE_MS)
  }

  /**
   * Returns a live health adjustment score (lower is healthier):
   * - Negative (-6..0): recently proven fast and clean node
   * - Positive (+5..+140): slow TTFB or recently stalled/errored node
   */
  fun scoreAdjustmentForKey(rawKey: String): Int {
    val key = rawKey.trim().lowercase()
    if (key.isEmpty()) return 0
    val entry = statsByKey[key] ?: return 0
    val now = SystemClock.elapsedRealtime()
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

  fun scoreAdjustmentForUrl(url: String): Int {
    val host = hostKeyOf(url) ?: return 0
    return scoreAdjustmentForKey(host)
  }

  private fun updateSuccessKey(key: String, ttfbMs: Double) {
    trimIfOversized()
    val now = SystemClock.elapsedRealtime()
    statsByKey.compute(key) { _, prev ->
      if (prev == null) {
        NodeStats(emaTtfbMs = ttfbMs, errorScore = 0.0, updatedAtElapsedMs = now)
      } else {
        val decay = decayFactor(now - prev.updatedAtElapsedMs)
        val nextTtfb = if (prev.emaTtfbMs <= 0.0) ttfbMs else prev.emaTtfbMs * 0.65 + ttfbMs * 0.35
        // Healthy open/read gently clears residual error penalty
        val nextErr = (prev.errorScore * decay * 0.55).coerceAtLeast(0.0)
        NodeStats(emaTtfbMs = nextTtfb, errorScore = nextErr, updatedAtElapsedMs = now)
      }
    }
  }

  private fun updateFailureKey(key: String, weight: Double) {
    trimIfOversized()
    val now = SystemClock.elapsedRealtime()
    statsByKey.compute(key) { _, prev ->
      if (prev == null) {
        NodeStats(emaTtfbMs = 0.0, errorScore = weight, updatedAtElapsedMs = now)
      } else {
        val decay = decayFactor(now - prev.updatedAtElapsedMs)
        val nextErr = (prev.errorScore * decay + weight).coerceAtMost(130.0)
        NodeStats(emaTtfbMs = prev.emaTtfbMs, errorScore = nextErr, updatedAtElapsedMs = now)
      }
    }
  }

  private fun trimIfOversized() {
    if (statsByKey.size <= MAX_ENTRIES) return
    val cutoff = SystemClock.elapsedRealtime() - 10 * 60_000L
    statsByKey.entries.removeIf { it.value.updatedAtElapsedMs < cutoff }
    if (statsByKey.size <= MAX_ENTRIES) return
    val targetSize = (MAX_ENTRIES * 3) / 4
    val toRemove = (statsByKey.size - targetSize).coerceAtLeast(1)
    statsByKey.entries
      .sortedBy { it.value.updatedAtElapsedMs }
      .take(toRemove)
      .forEach { statsByKey.remove(it.key, it.value) }
  }
}
