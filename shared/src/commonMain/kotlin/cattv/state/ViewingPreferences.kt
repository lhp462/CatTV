package cattv.state

import androidx.compose.runtime.Immutable
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.ui.unit.dp
import kotlinx.serialization.Serializable

@Serializable
enum class PerformanceMode(val label: String) { Auto("自动"), Smooth("流畅优先"), Quality("画质优先") }

@Immutable
@Serializable
data class ViewingPreferences(
  val performance: PerformanceMode = PerformanceMode.Auto,
  val columns: Int = 0,
  val largeText: Boolean = false,
  val animations: Boolean = true,
  val rememberStream: Boolean = false,
  val streams: Map<String, StreamPreference> = emptyMap(),
  val diagnostics: Boolean = false,
  val danmaku: Boolean = true,
  val rememberViewing: Boolean = true,
  val hideOffline: Boolean = false,
  val hintViews: Int = 0,
  val compactHeader: Boolean = true,
) {
  fun lightweight(lowSpec: Boolean) = performance == PerformanceMode.Smooth ||
    (performance == PerformanceMode.Auto && lowSpec)

  fun grid(tv: Boolean) = when {
    !tv -> GridCells.Adaptive(150.dp)
    columns in 3..6 -> GridCells.Fixed(columns)
    else -> GridCells.Adaptive(if (largeText) 275.dp else 240.dp)
  }
}

@Serializable
data class StreamPreference(val quality: String? = null, val line: String? = null)
