package cattv.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.view.WindowCompat
import cattv.App

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    WindowCompat.setDecorFitsSystemWindows(window, false)
    val app = application as CatTvApplication
    setContent {
      App(repo = app.repository, subscriptionStore = app.subscriptionStore)
    }
    // Compose paints an opaque backdrop itself; dropping the window background removes one full-screen
    // overdraw pass per frame (significant fill-rate saving on Mali-G31 class TV GPUs).
    window.decorView.post { window.setBackgroundDrawable(null) }
  }
}
