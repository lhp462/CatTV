package cattv.ui.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

@Composable
internal actual fun rememberPlaybackLifecycle(): StateFlow<Boolean> {
  val lifecycle = LocalLifecycleOwner.current.lifecycle
  fun visible() = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
  val foreground = remember(lifecycle) { MutableStateFlow(visible()) }
  DisposableEffect(lifecycle) {
    val observer = LifecycleEventObserver { _, _ -> foreground.value = visible() }
    lifecycle.addObserver(observer)
    onDispose {
      lifecycle.removeObserver(observer)
      foreground.value = false
    }
  }
  return foreground
}
