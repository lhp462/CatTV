package cattv.ui.screens

// Only the first rejection skips the wait. The coordinator still caps retries and
// requests a new URL through the platform's normal authenticated resolver.
internal fun streamRetryDelayMs(reason: String, attempt: Int): Long = when (attempt) {
  1 -> when (reason) {
    "stream_url_rejected" -> 0L
    "live_eof" -> 250L
    else -> 600L
  }
  2 -> 1_400L
  3 -> 2_400L
  else -> 3_500L
}
