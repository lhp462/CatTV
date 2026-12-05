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
  private var lastEvaluatedScript: String? = null
  private var distinctScriptsLoaded: Int = 0
  @Volatile private var engineReady: Boolean = false
  @Volatile private var cachedCryptoJs: String? = null

  private fun loadCryptoJs(): String {
    cachedCryptoJs?.let { return it }
    return appContext.assets.open("douyu/cryptojs.min.js").bufferedReader(Charsets.UTF_8).use { it.readText() }
      .also { cachedCryptoJs = it }
  }

  private suspend fun ensureEngineAndEval(homeH5EncScript: String, callExpr: String, errorMsg: String): String {
    val scriptToLoad = if (!engineReady) {
      withContext(Dispatchers.IO) { loadCryptoJs() }
    } else {
      null
    }
    return withContext(qjsDispatcher) {
      check(!closed.get()) { "DouyuJsSignerAndroid is closed" }
      // Periodically recreate context after many distinct room scripts so global symbols don't accumulate indefinitely.
      if (warmEngine != null && lastEvaluatedScript != homeH5EncScript && distinctScriptsLoaded >= 32) {
        runCatching { warmEngine?.close() }
        warmEngine = null
        lastEvaluatedScript = null
        distinctScriptsLoaded = 0
        engineReady = false
      }
      var qjs = warmEngine
      if (qjs == null) {
        val baseJs = scriptToLoad ?: loadCryptoJs()
        val created = QuickJs.create()
        try {
          created.evaluate("globalThis.window = globalThis; globalThis.self = globalThis;")
          created.evaluate(baseJs)
          warmEngine = created
          lastEvaluatedScript = null
          distinctScriptsLoaded = 0
          engineReady = true
          qjs = created
        } catch (t: Throwable) {
          runCatching { created.close() }
          throw t
        }
      }
      if (lastEvaluatedScript != homeH5EncScript) {
        qjs.evaluate(homeH5EncScript)
        lastEvaluatedScript = homeH5EncScript
        distinctScriptsLoaded += 1
      }
      (qjs.evaluate(callExpr) as? String)?.trim().orEmpty().also {
        if (it.isEmpty()) error(errorMsg)
      }
    }
  }

  private suspend fun resetEngineOnQjsThread() {
    withContext(qjsDispatcher) {
      runCatching { warmEngine?.close() }
      warmEngine = null
      lastEvaluatedScript = null
      distinctScriptsLoaded = 0
      engineReady = false
    }
  }

  fun trimMemory() {
    if (closed.get()) return
    cachedCryptoJs = null
    runCatching {
      executor.execute {
        runCatching { warmEngine?.close() }
        warmEngine = null
        lastEvaluatedScript = null
        distinctScriptsLoaded = 0
        engineReady = false
      }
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
      check(!closed.get()) { "DouyuJsSignerAndroid is closed" }
      suspendRunCatching {
        ensureEngineAndEval(homeH5EncScript, callExpr, "Empty Douyu signature output")
      }.getOrElse { firstErr ->
        if (closed.get()) throw firstErr
        // Recreate native context once if an anomalous upstream script polluted global state.
        resetEngineOnQjsThread()
        ensureEngineAndEval(homeH5EncScript, callExpr, "Empty Douyu signature output after reset")
      }
    }
  }

  override fun close() {
    if (!closed.compareAndSet(false, true)) return
    engineReady = false
    cachedCryptoJs = null
    runCatching {
      executor.execute {
        runCatching { warmEngine?.close() }
        warmEngine = null
        lastEvaluatedScript = null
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
