package cattv.ui

import cattv.state.PerformanceMode
import cattv.state.ViewingPreferences
import androidx.compose.ui.unit.IntSize
import cattv.ui.components.catalogFocusBounds
import cattv.ui.screens.streamRetryDelayMs
import cattv.ui.system.DeviceProfile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlaybackAndBrowsePolicyTest {
  private val tv = DeviceProfile(isSystemTv = true, refreshHz = 50f)

  @Test fun autoKeepsAvatarsAndUsesStaticFocusOn50HzTv() {
    assertTrue(tv.staticCardFocus)
    assertTrue(tv.fixedCatalogHeader)
    assertFalse(tv.lightweight)
    assertFalse(tv.copy(refreshHz = 60f).staticCardFocus)
    assertTrue(tv.copy(refreshHz = 59.94f, is32BitProcess = true).staticCardFocus)
    assertFalse(tv.copy(isSystemTv = false, is32BitProcess = true).staticCardFocus)
    assertFalse(tv.copy(isSystemTv = false).staticCardFocus)
    assertFalse(tv.copy(isSystemTv = false).fixedCatalogHeader)
  }

  @Test fun explicitSettingsOverrideAdaptiveFocusAndHeader() {
    val quality = tv.copy(preferences = ViewingPreferences(performance = PerformanceMode.Quality))
    assertFalse(quality.staticCardFocus)
    assertFalse(quality.fixedCatalogHeader)
    assertTrue(quality.copy(preferences = quality.preferences.copy(animations = false)).staticCardFocus)
    assertFalse(tv.copy(preferences = ViewingPreferences(compactHeader = false)).fixedCatalogHeader)
    assertTrue(tv.copy(refreshHz = 60f, isLowSpecDevice = true).staticCardFocus)
  }

  @Test fun focusBoundsLeaveVerticalRoomWithoutShiftingColumns() {
    val bounds = catalogFocusBounds(IntSize(320, 200))
    assertEquals(-50f, bounds.top)
    assertEquals(250f, bounds.bottom)
    assertEquals(0f, bounds.left)
    assertEquals(320f, bounds.right)
  }

  @Test fun onlyFirstRejectionRefreshesImmediately() {
    assertEquals(listOf(0L, 1400L, 2400L, 3500L), (1..4).map { streamRetryDelayMs("stream_url_rejected", it) })
    assertEquals(250L, streamRetryDelayMs("live_eof", 1))
    assertEquals(600L, streamRetryDelayMs("player_error", 1))
    assertEquals(1400L, streamRetryDelayMs("resolve_retry", 2))
  }
}
