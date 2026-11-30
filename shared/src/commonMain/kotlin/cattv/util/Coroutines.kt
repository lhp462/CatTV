package cattv.util

import kotlinx.coroutines.CancellationException

/**
 * Coroutine-safe equivalent of [runCatching] that always rethrows [CancellationException]
 * so structured concurrency cancellation is never silently swallowed.
 */
inline fun <T> suspendRunCatching(block: () -> T): Result<T> {
  return try {
    Result.success(block())
  } catch (ce: CancellationException) {
    throw ce
  } catch (t: Throwable) {
    Result.failure(t)
  }
}
