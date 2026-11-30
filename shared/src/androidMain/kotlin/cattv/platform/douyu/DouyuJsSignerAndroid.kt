package cattv.platform.douyu

import android.content.Context
import app.cash.quickjs.QuickJs
import cattv.util.suspendRunCatching
import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Evaluates Douyu's `homeH5Enc` signature script using the native C QuickJS engine (`libquickjs.so`).
 * Confines `QuickJs.create()`, `evaluate()`, and `close()` to a single dedicated OS thread so
 * QuickJS's thread-affine `rt->stack_top` check never trips across thread-pool workers.
 */
class DouyuJsSignerAndroid(
  private val appContext: Context,
) : Closeable {
  private val closed = AtomicBoolean(false)
  private val executor = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "cattv-quickjs-douyu").apply { isDaemon = true }
  }
  private val qjsDispatcher: ExecutorCoroutineDispatcher = executor.asCoroutineDispatcher()
  private val engineMutex = Mutex()

  // Strictly confined to `executor`'s single thread.
  private var warmEngine: QuickJs? = null

  private fun loadCryptoJs(): String {
    return appContext.assets.open("douyu/cryptojs.min.js").bufferedReader(Charsets.UTF_8).use { it.readText() }
  }

  private suspend fun ensureEngineLoaded(): Boolean {
    val alreadyReady = withContext(qjsDispatcher) {
      check(!closed.get()) { "DouyuJsSignerAndroid is closed" }
      warmEngine != null
    }
    if (alreadyReady) return true

    val script = withContext(Dispatchers.IO) { loadCryptoJs() }
    withContext(qjsDispatcher) {
      check(!closed.get()) { "DouyuJsSignerAndroid is closed" }
      if (warmEngine != null) return@withContext
      val engine = QuickJs.create()
      try {
        engine.evaluate("globalThis.window = globalThis; globalThis.self = globalThis;")
        engine.evaluate(script)
        warmEngine = engine
      } catch (t: Throwable) {
        runCatching { engine.close() }
        throw t
      }
    }
    return true
  }

  private suspend fun evalOnce(homeH5EncScript: String, callExpr: String, errorMsg: String): String {
    ensureEngineLoaded()
    return withContext(qjsDispatcher) {
      check(!closed.get()) { "DouyuJsSignerAndroid is closed" }
      val qjs = warmEngine ?: error("Douyu QuickJS engine unavailable")
      qjs.evaluate(homeH5EncScript)
      (qjs.evaluate(callExpr) as? String)?.trim().orEmpty().also {
        if (it.isEmpty()) error(errorMsg)
      }
    }
  }

  private suspend fun resetEngineOnQjsThread() {
    withContext(qjsDispatcher) {
      runCatching { warmEngine?.close() }
      warmEngine = null
    }
  }

  suspend fun signParams(
    homeH5EncScript: String,
    roomId: String,
    did: String,
    tsSeconds: Long,
  ): String {
    check(!closed.get()) { "DouyuJsSignerAndroid is closed" }
    val ridJs = jsString(roomId)
    val didJs = jsString(did)
    val callExpr = "String(ub98484234($ridJs,$didJs,$tsSeconds));"

    return engineMutex.withLock {
      suspendRunCatching {
        evalOnce(homeH5EncScript, callExpr, "Empty Douyu signature output")
      }.getOrElse {
        // Recreate native context once if an anomalous upstream script polluted global state.
        resetEngineOnQjsThread()
        evalOnce(homeH5EncScript, callExpr, "Empty Douyu signature output after reset")
      }
    }
  }

  override fun close() {
    if (!closed.compareAndSet(false, true)) return
    runCatching {
      executor.execute {
        runCatching { warmEngine?.close() }
        warmEngine = null
      }
    }
    runCatching { qjsDispatcher.close() }
  }
}

private fun jsString(input: String): String {
  val escaped = buildString(input.length + 4) {
    input.forEach { ch ->
      when (ch) {
        '\\' -> append("\\\\")
        '"' -> append("\\\"")
        '\n' -> append("\\n")
        '\r' -> append("\\r")
        '\t' -> append("\\t")
        else -> append(ch)
      }
    }
  }
  return "\"$escaped\""
}
