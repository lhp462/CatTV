package cattv.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.focus.FocusRequester
import kotlinx.coroutines.delay

/**
 * Deterministic frame-synchronized focus acquisition for TV dialogs & overlays.
 * Retries across layout frames until [hasFocus] confirms focus actually landed.
 */
suspend fun requestFocusWithRetry(
  primary: FocusRequester,
  fallback: FocusRequester? = null,
  hasFocus: () -> Boolean,
  maxAttempts: Int = 12,
) {
  repeat(maxAttempts) { attempt ->
    withFrameNanos { }
    if (hasFocus()) return
    runCatching { primary.requestFocus() }
    withFrameNanos { }
    if (hasFocus()) return
    if (fallback != null) {
      runCatching { fallback.requestFocus() }
      withFrameNanos { }
      if (hasFocus()) return
    }
    delay(if (attempt < 5) 20L else 35L)
  }
}

@Composable
fun TvDialogFocusEffect(
  key1: Any? = Unit,
  enabled: Boolean = true,
  primary: FocusRequester,
  fallback: FocusRequester? = null,
  hasFocus: () -> Boolean,
  maxAttempts: Int = 12,
) {
  LaunchedEffect(key1, enabled) {
    if (!enabled) return@LaunchedEffect
    requestFocusWithRetry(
      primary = primary,
      fallback = fallback,
      hasFocus = hasFocus,
      maxAttempts = maxAttempts,
    )
  }
}
