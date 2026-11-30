package cattv.ui.screens

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import cattv.model.Platform
import cattv.state.AppState
import cattv.ui.screens.bilibili.BilibiliHomeScreen
import cattv.ui.screens.douyin.DouyinHomeScreen
import cattv.ui.screens.douyu.DouyuHomeScreen
import cattv.ui.screens.huya.HuyaHomeScreen

@Composable
fun PlatformScreen(
  appState: AppState,
  modifier: Modifier = Modifier,
  bilibiliLoggedIn: Boolean = false,
  onOpenBilibiliLogin: () -> Unit = {},
  onLogoutBilibili: () -> Unit = {},
  douyuLoggedIn: Boolean = false,
  onOpenDouyuLogin: () -> Unit = {},
  onLogoutDouyu: () -> Unit = {},
) {
  val subscribedForPlatform = appState.subscribedPartitions.filter { it.platform == appState.selectedPlatform }
  if (appState.simpleModeForSelectedPlatform && subscribedForPlatform.isNotEmpty()) {
    key(appState.selectedPlatform) {
      SimpleModePlatformScreen(
        appState = appState,
        partitions = subscribedForPlatform,
        bilibiliLoggedIn = bilibiliLoggedIn,
        onOpenBilibiliLogin = onOpenBilibiliLogin,
        onLogoutBilibili = onLogoutBilibili,
        douyuLoggedIn = douyuLoggedIn,
        onOpenDouyuLogin = onOpenDouyuLogin,
        onLogoutDouyu = onLogoutDouyu,
        modifier = modifier.fillMaxSize(),
      )
    }
    return
  }

  key(appState.selectedPlatform, appState.simpleModeForSelectedPlatform) {
    when (appState.selectedPlatform) {
      Platform.Douyu -> DouyuHomeScreen(
        appState = appState,
        douyuLoggedIn = douyuLoggedIn,
        onOpenDouyuLogin = onOpenDouyuLogin,
        onLogoutDouyu = onLogoutDouyu,
        modifier = modifier.fillMaxSize(),
      )
      Platform.Huya -> HuyaHomeScreen(appState = appState, modifier = modifier.fillMaxSize())
      Platform.Douyin -> DouyinHomeScreen(appState = appState, modifier = modifier.fillMaxSize())
      Platform.Bilibili -> BilibiliHomeScreen(
        appState = appState,
        bilibiliLoggedIn = bilibiliLoggedIn,
        onOpenBilibiliLogin = onOpenBilibiliLogin,
        onLogoutBilibili = onLogoutBilibili,
        modifier = modifier.fillMaxSize(),
      )
      else -> Text(
        text = "暂未实现：${appState.selectedPlatform.title}",
        style = MaterialTheme.typography.bodyMedium,
        modifier = modifier,
      )
    }
  }
}
