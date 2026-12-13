package cattv.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.Modifier
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.foundation.lazy.grid.LazyGridState
import cattv.state.AppState
import cattv.ui.system.LocalIsTv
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

// Only mark a restore complete after the attached focus target actually received focus.
internal class RoomFocusTarget {
  val requester = FocusRequester()
  var focused = false
  val modifier = Modifier.focusRequester(requester).onFocusChanged { focused = it.hasFocus }
}

@Composable
internal fun rememberRoomFocus(
  appState: AppState,
  grid: LazyGridState,
  index: Int,
  ready: Boolean,
  fallback: FocusRequester? = null,
  revealChild: suspend () -> Unit = {},
): RoomFocusTarget {
  val key = appState.lastFocusedStreamerKey
  val tv = LocalIsTv
  val target = remember(key) { RoomFocusTarget() }
  val reveal = rememberUpdatedState(revealChild)
  LaunchedEffect(key, tv, index, ready, grid) {
    if (key == null || !ready) return@LaunchedEffect
    if (!tv) {
      appState.consumeLastFocusedStreamerKey(key)
      return@LaunchedEffect
    }
    if (index >= 0) {
      if (grid.layoutInfo.visibleItemsInfo.none { it.index == index }) grid.scrollToItem(index)
      reveal.value()
      requestFocusWithRetry(target.requester, hasFocus = { target.focused }, maxAttempts = 6)
    }
    if (target.focused) appState.consumeLastFocusedStreamerKey(key)
    else if (fallback != null) {
      withFrameNanos { }
      runCatching { fallback.requestFocus() }.onSuccess { appState.consumeLastFocusedStreamerKey(key) }
    }
  }
  return target
}
