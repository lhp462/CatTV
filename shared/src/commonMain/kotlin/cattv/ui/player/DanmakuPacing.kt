package cattv.ui.player

/** Evaluate frame pressure over complete windows, with hysteresis to prevent oscillation. */
internal class DanmakuPacing(private val lightweight: Boolean, refreshHz: Float = 60f) {
  private val lateThresholdNs = maxOf(24_000_000L, (1_450_000_000.0 / (refreshHz.takeIf { it in 20f..240f } ?: 60f)).toLong())
  private var previous = 0L
  private var lastDraw = 0L
  private var samples = 0
  private var late = 0
  private var pressure = 0

  fun reset() {
    previous = 0L
    lastDraw = 0L
    samples = 0
    late = 0
    pressure = 0
  }

  fun shouldDraw(now: Long): Boolean {
    if (previous != 0L) {
      if (now - previous > lateThresholdNs) late++
      if (++samples >= 90) {
        pressure = when {
          late >= 20 -> (pressure + 1).coerceAtMost(3)
          late <= 5 -> (pressure - 1).coerceAtLeast(0)
          else -> pressure
        }
        samples = 0
        late = 0
      }
    }
    previous = now
    if ((lightweight || pressure >= 2) && lastDraw != 0L && now - lastDraw < 30_000_000L) return false
    lastDraw = now
    return true
  }

  fun limit(max: Int) = if (pressure > 0) minOf(max, 12) else max
}
