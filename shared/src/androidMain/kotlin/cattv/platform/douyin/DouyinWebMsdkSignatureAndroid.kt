package cattv.platform.douyin

import android.content.Context
import app.cash.quickjs.QuickJs
import cattv.util.suspendRunCatching
import java.io.Closeable
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * WebMsSDK signature generator using a warm native C QuickJS context (`libquickjs.so`).
 * Confines `QuickJs.create()`, `evaluate()`, and `close()` to a single dedicated OS thread
 * and drops the raw 636 KB `webmssdk.js` source string immediately after pre-evaluation.
 */
internal class DouyinWebMsdkSignatureAndroid(
  private val appContext: Context,
) : Closeable {
  companion object {
    private const val WEB_MSSDK_JS_RESOURCE = "douyin/webmssdk.js"

    private val MS_STUB_KEYS = arrayOf(
      "live_id",
      "aid",
      "version_code",
      "webcast_sdk_version",
      "room_id",
      "sub_room_id",
      "sub_channel_id",
      "did_rule",
      "user_unique_id",
      "device_platform",
      "device_type",
      "ac",
      "identity",
    )
    private val HEX_CHARS = "0123456789abcdef".toCharArray()
  }

  private val closed = AtomicBoolean(false)
  private val executor = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "cattv-quickjs-douyin").apply { isDaemon = true }
  }
  private val qjsDispatcher: ExecutorCoroutineDispatcher = executor.asCoroutineDispatcher()
  private val engineMutex = Mutex()

  // Strictly confined to `executor`'s single thread.
  private var warmEngine: QuickJs? = null
  @Volatile private var engineReady: Boolean = false

  private fun loadWebMsSdkJs(): String {
    val cl = appContext.classLoader
    val stream = cl.getResourceAsStream(WEB_MSSDK_JS_RESOURCE)
      ?: error("Missing resource $WEB_MSSDK_JS_RESOURCE")
    return stream.use { it.readBytes().toString(Charsets.UTF_8) }
  }

  private suspend fun resetEngineOnQjsThread() {
    withContext(qjsDispatcher) {
      runCatching { warmEngine?.close() }
      warmEngine = null
      engineReady = false
    }
  }

  fun trimMemory() {
    if (closed.get()) return
    runCatching {
      executor.execute {
        runCatching { warmEngine?.close() }
        warmEngine = null
        engineReady = false
      }
    }
  }

  private fun md5Hex(input: String): String {
    val bytes = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
    val out = CharArray(bytes.size * 2)
    for (i in bytes.indices) {
      val v = bytes[i].toInt() and 0xFF
      out[i * 2] = HEX_CHARS[v ushr 4]
      out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
    }
    return String(out)
  }

  private fun msStub(roomId: String, userUniqueId: String, webcastSdkVersion: String): String {
    val sb = StringBuilder(192)
    for (idx in MS_STUB_KEYS.indices) {
      if (idx > 0) sb.append(',')
      val key = MS_STUB_KEYS[idx]
      sb.append(key).append('=')
      when (key) {
        "live_id" -> sb.append("1")
        "aid" -> sb.append("6383")
        "version_code" -> sb.append("180800")
        "webcast_sdk_version" -> sb.append(webcastSdkVersion)
        "room_id" -> sb.append(roomId)
        "did_rule" -> sb.append("3")
        "user_unique_id" -> sb.append(userUniqueId)
        "device_platform" -> sb.append("web")
        "identity" -> sb.append("audience")
      }
    }
    return md5Hex(sb.toString())
  }

  private suspend fun evalSignature(expr: String): String {
    // Load 636 KB script on Dispatchers.IO only on cold start; single qjsDispatcher hop when already warm.
    val scriptToLoad = if (!engineReady) {
      withContext(Dispatchers.IO) { loadWebMsSdkJs() }
    } else {
      null
    }
    return withContext(qjsDispatcher) {
      check(!closed.get()) { "DouyinWebMsdkSignatureAndroid is closed" }
      var qjs = warmEngine
      if (qjs == null) {
        val script = scriptToLoad ?: loadWebMsSdkJs()
        val created = QuickJs.create()
        try {
          created.evaluate(script)
          warmEngine = created
          engineReady = true
          qjs = created
        } catch (t: Throwable) {
          runCatching { created.close() }
          throw t
        }
      }
      var attempt = 0
      while (attempt < 12) {
        attempt += 1
        val v = qjs.evaluate(expr)
        val sig = (v as? String).orEmpty().trim()
        if (sig.isNotBlank() && !sig.contains('-') && !sig.contains('=')) {
          return@withContext sig
        }
      }
      ""
    }
  }

  suspend fun signature(roomId: String, userUniqueId: String, webcastSdkVersion: String, userAgent: String): String {
    check(!closed.get()) { "DouyinWebMsdkSignatureAndroid is closed" }
    val stub = msStub(roomId = roomId, userUniqueId = userUniqueId, webcastSdkVersion = webcastSdkVersion)
    val expr = "getMSSDKSignature(${stub.toJsStringLiteral()}, ${userAgent.toJsStringLiteral()})"

    return engineMutex.withLock {
      check(!closed.get()) { "DouyinWebMsdkSignatureAndroid is closed" }
      val first = suspendRunCatching { evalSignature(expr) }
        .onFailure { err -> cattv.util.AppLog.w("CatTV-Douyin", "WebMsSDK signature first attempt failed: ${err.message}") }
        .getOrDefault("")
      if (first.isNotBlank()) return@withLock first
      if (closed.get()) error("DouyinWebMsdkSignatureAndroid is closed")

      resetEngineOnQjsThread()
      val retry = evalSignature(expr)
      if (retry.isBlank()) error("empty/invalid douyin WebMsSDK signature")
      retry
    }
  }

  override fun close() {
    if (!closed.compareAndSet(false, true)) return
    engineReady = false
    runCatching {
      executor.execute {
        runCatching { warmEngine?.close() }
        warmEngine = null
      }
    }
    runCatching { qjsDispatcher.close() }
  }

  private fun String.toJsStringLiteral(): String =
    buildString(this.length + 2) {
      append('"')
      for (ch in this@toJsStringLiteral) {
        when (ch) {
          '\\' -> append("\\\\")
          '"' -> append("\\\"")
          '\n' -> append("\\n")
          '\r' -> append("\\r")
          '\t' -> append("\\t")
          else -> append(ch)
        }
      }
      append('"')
    }
}
