package cattv

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import cattv.repo.CatTvRepository
import cattv.repo.fake.FakeCatTvRepository
import cattv.state.InMemorySubscriptionStore
import cattv.state.Screen
import cattv.state.SubscriptionStore
import androidx.compose.foundation.background
import cattv.theme.CatTvTheme
import cattv.ui.RootScaffold
import cattv.ui.components.CatTvBackground
import cattv.ui.system.DeviceProfile
import cattv.ui.system.LocalDeviceProfile
import cattv.ui.system.rememberHardwareDeviceCapabilities

@Composable
fun App(
  repo: CatTvRepository = FakeCatTvRepository(),
  subscriptionStore: SubscriptionStore = InMemorySubscriptionStore,
) {
  val ready by androidx.compose.runtime.produceState<cattv.state.AppState?>(null, repo, subscriptionStore) {
    value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
      cattv.state.AppState(repo, subscriptionStore)
    }
  }
  val appState = ready
  if (appState == null) {
    androidx.compose.foundation.layout.Box(Modifier.fillMaxSize().background(cattv.theme.CatTvColors.NightBgPrimary), contentAlignment = androidx.compose.ui.Alignment.Center) {
      androidx.compose.material3.Text("CatTV", color = cattv.theme.CatTvColors.HubAccent, style = MaterialTheme.typography.headlineLarge)
    }
    return
  }
  val hwCaps = rememberHardwareDeviceCapabilities()
  var dpadDetected by remember { mutableStateOf(hwCaps.isSystemTv) }

  BoxWithConstraints(
    modifier = Modifier
      .fillMaxSize()
      .onPreviewKeyEvent { event ->
        if (!dpadDetected && event.type == KeyEventType.KeyDown) {
          when (event.key) {
            Key.DirectionUp,
            Key.DirectionDown,
            Key.DirectionLeft,
            Key.DirectionRight,
            Key.DirectionCenter,
            Key.Menu,
            Key.Info,
            Key.ChannelUp,
            Key.ChannelDown,
            Key.MediaPlayPause,
            -> dpadDetected = true
            else -> Unit
          }
        }
        false
      },
  ) {
    val isLargeLandscape = maxWidth > maxHeight && maxWidth >= 680.dp
    val deviceProfile = remember(hwCaps, isLargeLandscape, dpadDetected, appState.uiFormFactorMode, appState.preferences) {
      DeviceProfile(
        preferences = appState.preferences,
        isSystemTv = hwCaps.isSystemTv,
        hasTouchscreen = hwCaps.hasTouchscreen,
        hasCamera = hwCaps.hasCamera,
        isLowSpecDevice = hwCaps.isLowSpecDevice,
        isLargeLandscape = isLargeLandscape,
        dpadDetected = dpadDetected,
        mode = appState.uiFormFactorMode,
      )
    }

    CompositionLocalProvider(LocalDeviceProfile provides deviceProfile) {
      CatTvTheme(themeMode = appState.themeMode) {
        val skipBg = appState.currentScreen == Screen.Player && (deviceProfile.isTv || appState.playerFullscreen)
        // No full-screen Surface fill here: CatTvBackground already paints the opaque canvas (saves a GPU overdraw pass).
        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onBackground) {
          CatTvBackground(skipGradient = skipBg) {
            RootScaffold(appState = appState)
          }
        }
      }
    }
  }
}
