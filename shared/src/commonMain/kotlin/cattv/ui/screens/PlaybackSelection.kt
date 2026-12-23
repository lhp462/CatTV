package cattv.ui.screens

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import cattv.state.StreamPreference

/** Per room. Only an explicit selection that actually rendered can become a default. */
internal class PlaybackSelection(initial: StreamPreference?) {
  var current by mutableStateOf(initial ?: StreamPreference())
    private set
  private var lastRendered: StreamPreference? = null
  private var preferred = current
  private var pending: StreamPreference? = null

  fun choose(next: StreamPreference): Boolean {
    if (next == current) return false
    // A prior automatic failover must not silently become the user's preferred line.
    val base = pending ?: preferred
    pending = if (next.line == current.line) next.copy(line = base.line) else next
    current = next
    return true
  }

  fun rotate(line: String?) {
    pending = null
    current = current.copy(line = line)
  }

  fun rollback(): Boolean {
    if (pending == null) return false
    pending = null
    current = lastRendered ?: return false
    return true
  }

  fun rendered(): StreamPreference? {
    lastRendered = current
    val confirmed = pending
    if (confirmed != null) preferred = confirmed
    pending = null
    return confirmed
  }
}
