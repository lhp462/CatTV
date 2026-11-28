package cattv.platform.douyin

import android.content.Context
import app.cash.quickjs.QuickJs
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * WebMsSDK signature generator using a warm native C QuickJS context (`libquickjs.so`).
 * Pre-evaluates `douyin/webmssdk.js` once in native memory so room connects avoid re-parsing the SDK bundle.
 */
internal class DouyinWebMsdkSignatureAndroid(
  private val appContext: Context,
) {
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

  private val cachedWebMsSdkJs: String by lazy {
    val cl = appContext.classLoader
    val stream = cl.getResourceAsStream(WEB_MSSDK_JS_RESOURCE)
      ?: error("Missing resource $WEB_MSSDK_JS_RESOURCE")
    stream.use { it.readBytes().toString(Charsets.UTF_8) }
  }

  private val engineMutex = Mutex()
  private var warmEngine: QuickJs? = null

  private fun getOrInitEngine(): QuickJs {
    warmEngine?.let { return it }
    val engine = QuickJs.create()
    try {
      engine.evaluate(cachedWebMsSdkJs)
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

  suspend fun signature(roomId: String, userUniqueId: String, webcastSdkVersion: String, userAgent: String): String =
    withContext(Dispatchers.Default) {
      val stub = msStub(roomId = roomId, userUniqueId = userUniqueId, webcastSdkVersion = webcastSdkVersion)
      val expr = "getMSSDKSignature(${stub.toJsStringLiteral()}, ${userAgent.toJsStringLiteral()})"

      engineMutex.withLock {
        fun evalWith(qjs: QuickJs): String {
          var attempt = 0
          while (attempt < 12) {
            attempt += 1
            val v = qjs.evaluate(expr)
            val sig = (v as? String).orEmpty().trim()
            if (sig.isNotBlank() && !sig.contains('-') && !sig.contains('=')) {
              return sig
            }
          }
          return ""
        }

        val first = runCatching { evalWith(getOrInitEngine()) }.getOrDefault("")
        if (first.isNotBlank()) return@withLock first

        resetEngine()
        val retry = evalWith(getOrInitEngine())
        if (retry.isBlank()) error("empty/invalid douyin WebMsSDK signature")
        retry
      }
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
