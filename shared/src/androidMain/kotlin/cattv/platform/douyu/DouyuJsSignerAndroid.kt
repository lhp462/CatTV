package cattv.platform.douyu

import android.content.Context
import app.cash.quickjs.QuickJs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Evaluates Douyu's `homeH5Enc` signature script using the native C QuickJS engine (`libquickjs.so`).
 * Keeps a single warm QuickJS context with CryptoJS pre-compiled in native memory (<1ms per room sign).
 */
class DouyuJsSignerAndroid(
  private val appContext: Context,
) {
  private val cryptoJs: String by lazy {
    appContext.assets.open("douyu/cryptojs.min.js").bufferedReader(Charsets.UTF_8).use { it.readText() }
  }

  private val engineMutex = Mutex()
  private var warmEngine: QuickJs? = null

  private fun getOrInitEngine(): QuickJs {
    warmEngine?.let { return it }
    val engine = QuickJs.create()
    try {
      engine.evaluate("globalThis.window = globalThis; globalThis.self = globalThis;")
      engine.evaluate(cryptoJs)
      warmEngine = engine
      return engine
    } catch (t: Throwable) {
      runCatching { engine.close() }
      throw t
    }
  }

  private fun resetEngine() {
    runCatching { warmEngine?.close() }
    warmEngine = null
  }

  suspend fun signParams(
    homeH5EncScript: String,
    roomId: String,
    did: String,
    tsSeconds: Long,
  ): String = withContext(Dispatchers.Default) {
    val ridJs = jsString(roomId)
    val didJs = jsString(did)
    val callExpr = "String(ub98484234($ridJs,$didJs,$tsSeconds));"

    engineMutex.withLock {
      runCatching {
        val qjs = getOrInitEngine()
        qjs.evaluate(homeH5EncScript)
        (qjs.evaluate(callExpr) as? String)?.trim().orEmpty().also {
          if (it.isEmpty()) error("Empty Douyu signature output")
        }
      }.getOrElse {
        // Recreate native context once if an anomalous upstream script polluted global state.
        resetEngine()
        val qjs = getOrInitEngine()
        qjs.evaluate(homeH5EncScript)
        (qjs.evaluate(callExpr) as? String)?.trim().orEmpty().also {
          if (it.isEmpty()) error("Empty Douyu signature output after reset")
        }
      }
    }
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
