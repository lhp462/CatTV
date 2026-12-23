package cattv.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.ReportDrawnWhen
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import cattv.App
import cattv.state.AppState
import cattv.ui.system.DeviceMediaCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    WindowCompat.setDecorFitsSystemWindows(window, false)
    val app = application as CatTvApplication
    val ready = mutableStateOf<AppState?>(null)
    // Overlap local data loading with Compose setup. The window supplies the launch logo.
    lifecycleScope.launch {
      ready.value = withContext(Dispatchers.IO) { AppState(app.repository, app.subscriptionStore) }
    }
    setContent {
      ReportDrawnWhen { ready.value != null }
      val state = ready.value ?: return@setContent
      App(state)
      LaunchedEffect(state) {
        // Only remove the launch background once the opaque app content is composed.
        window.setBackgroundDrawable(null)
        delay(1_500L)
        DeviceMediaCapabilities.warmUpAsync()
      }
    }
  }
}
