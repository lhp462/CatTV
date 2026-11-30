package cattv.ui.system

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

private class PendingFullscreenAction {
  private var pending: Runnable? = null

  fun cancel(view: View) {
    pending?.let { view.removeCallbacks(it) }
    pending = null
  }

  fun post(view: View, block: () -> Unit) {
    cancel(view)
    val runnable = Runnable {
      pending = null
      block()
    }
    pending = runnable
    view.post(runnable)
  }
}

@Composable
actual fun FullscreenEffect(
  enabled: Boolean,
  lockLandscape: Boolean,
  exitToPortrait: Boolean,
) {
  val view = LocalView.current
  val activity = view.context.findActivity() ?: return
  val window = activity.window
  val pendingAction = remember(view) { PendingFullscreenAction() }

  // One-time cleanup on screen exit: cancel any queued hide/show runnable and restore initial window state.
  DisposableEffect(view, window) {
    val controller = WindowCompat.getInsetsController(window, view)
    val prevBehavior = controller.systemBarsBehavior
    val prevOrientation = activity.requestedOrientation

    onDispose {
      pendingAction.cancel(view)
      controller.systemBarsBehavior = prevBehavior
      controller.show(WindowInsetsCompat.Type.systemBars())
      activity.requestedOrientation = prevOrientation
    }
  }

  // Incremental state updates without triggering full dispose/re-enter orientation flicker.
  LaunchedEffect(view, window, enabled, lockLandscape, exitToPortrait) {
    val controller = WindowCompat.getInsetsController(window, view)
    pendingAction.cancel(view)

    if (enabled) {
      controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
      controller.hide(WindowInsetsCompat.Type.systemBars())
      // Some devices ignore hide() during rotation/layout. Post a tracked second attempt.
      pendingAction.post(view) { controller.hide(WindowInsetsCompat.Type.systemBars()) }
      if (lockLandscape) {
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
      }
    } else {
      controller.show(WindowInsetsCompat.Type.systemBars())
      pendingAction.post(view) { controller.show(WindowInsetsCompat.Type.systemBars()) }
      if (exitToPortrait) {
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
      } else if (lockLandscape) {
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
      }
    }
  }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
  is Activity -> this
  is ContextWrapper -> baseContext.findActivity()
  else -> null
}
