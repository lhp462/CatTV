package cattv.ui.system

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.Dp
import kotlinx.serialization.Serializable

@Serializable
enum class UiFormFactorMode {
  Auto,
  Tv,
  Mobile,
}

@Immutable
data class DeviceProfile(
  val preferences: cattv.state.ViewingPreferences = cattv.state.ViewingPreferences(),
  val isSystemTv: Boolean = false,
  val hasTouchscreen: Boolean = true,
  val hasCamera: Boolean = true,
  val isLowSpecDevice: Boolean = false,
  val isLargeLandscape: Boolean = false,
  val dpadDetected: Boolean = false,
  val mode: UiFormFactorMode = UiFormFactorMode.Auto,
) {
  val lightweight: Boolean get() = preferences.lightweight(isLowSpecDevice)
  val isTv: Boolean
    get() = when (mode) {
      UiFormFactorMode.Tv -> true
      UiFormFactorMode.Mobile -> false
      UiFormFactorMode.Auto -> isSystemTv || !hasTouchscreen || (isLargeLandscape && dpadDetected)
    }
}

val LocalDeviceProfile = staticCompositionLocalOf { DeviceProfile() }

val LocalIsTv: Boolean
  @Composable get() = LocalDeviceProfile.current.isTv

@Composable
expect fun rememberHardwareDeviceCapabilities(): HardwareDeviceCapabilities

@Composable
expect fun currentScreenHeightDp(): Dp

@Immutable
data class HardwareDeviceCapabilities(
  val isSystemTv: Boolean,
  val hasTouchscreen: Boolean,
  val hasCamera: Boolean,
  val isLowSpecDevice: Boolean = false,
)

@Immutable
data class DeviceMediaSummary(
  val deviceModel: String,
  val androidVersion: String,
  val socFamilyLabel: String,
  val displayHdrLabel: String,
  val decodersLabel: String,
  val autoRenderStrategyLabel: String,
)

@Composable
expect fun rememberDeviceMediaSummary(): DeviceMediaSummary

expect fun formatCurrentClockHm(): String

interface PlayerSystemController {
  fun getBrightness(): Float
  fun setBrightness(fraction: Float)
  fun resetBrightness() {}
  fun getVolume(): Float
  fun setVolume(fraction: Float)
}

@Composable
expect fun rememberPlayerSystemController(): PlayerSystemController
