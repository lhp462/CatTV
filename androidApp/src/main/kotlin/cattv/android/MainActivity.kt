package cattv.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.remember
import androidx.core.view.WindowCompat
import cattv.App
import cattv.repo.android.AndroidCatTvRepository
import cattv.state.SubscriptionStoreAndroid
import cattv.util.AppLog

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    AppLog.init(applicationContext)
    WindowCompat.setDecorFitsSystemWindows(window, false)
    setContent {
      val repo = remember { AndroidCatTvRepository(applicationContext) }
      val subscriptionStore = remember { SubscriptionStoreAndroid(applicationContext) }
      App(repo = repo, subscriptionStore = subscriptionStore)
    }
    // Compose paints an opaque backdrop itself; dropping the window background removes one full-screen
    // overdraw pass per frame (significant fill-rate saving on Mali-G31 class TV GPUs).
    window.decorView.post { window.setBackgroundDrawable(null) }
  }
}
