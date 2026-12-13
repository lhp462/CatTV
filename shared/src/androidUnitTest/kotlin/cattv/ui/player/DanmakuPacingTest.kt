package cattv.ui.player

import kotlin.test.Test
import kotlin.test.assertEquals

class DanmakuPacingTest {
  @Test fun smoothModeLimitsDrawsOn60Hz() {
    val pacing = DanmakuPacing(true)
    assertEquals(30, (1..60).count { pacing.shouldDraw(it * 16_666_667L) })
  }

  @Test fun reduceDensityBeforeSkippingFramesAndRecover() {
    val pacing = DanmakuPacing(false)
    var clock = 1L
    fun frame(dt: Long): Boolean { clock += dt; return pacing.shouldDraw(clock) }
    repeat(91) { frame(26_000_000L) }
    assertEquals(12, pacing.limit(24))
    repeat(90) { frame(26_000_000L) }
    assertEquals(10, (1..20).count { frame(16_666_667L) })
    repeat(180) { frame(16_666_667L) }
    assertEquals(24, pacing.limit(24))
  }
}
