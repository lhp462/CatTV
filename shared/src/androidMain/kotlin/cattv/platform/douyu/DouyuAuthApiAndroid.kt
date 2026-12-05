package cattv.platform.douyu

import android.os.SystemClock
import cattv.net.SharedOkHttp
import cattv.net.awaitCancellable
import cattv.repo.DouyuQrCode
import cattv.repo.DouyuQrPollResult
import cattv.repo.DouyuQrStatus
import cattv.util.AppLog
import cattv.util.asIntOrNull
import cattv.util.asJsonObjectOrNull
import cattv.util.asStringOrNull
import cattv.util.suspendRunCatching
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Douyu Passport QR login client mirroring Douyu web passport (`passport.douyu.com`):
 * 1. `POST /scan/generateCode` (`client_id=1`) -> returns QR URL & scan `code`
 * 2. `GET /japi/scan/auth?time=<ms>&code=<code>` -> polls scan/confirm state
 * 3. On `error == 0`, executes the callback `data.url` using an isolated per-session [CookieJar]
 *    so all `.douyu.com` auth cookies (`acf_auth`, `acf_uid`, `acf_ltkid`, `dy_did`, etc.)
 *    across redirect hops are captured and persisted without cross-session races.
 */
class DouyuAuthApiAndroid(
  private val cookieStore: DouyuCookieStoreAndroid,
  private val onSessionUpdated: () -> Unit = {},
) {
  private val json = Json { ignoreUnknownKeys = true; isLenient = true }

  private data class CookieKey(
    val domain: String,
    val path: String,
    val name: String,
  )

  private class SessionCookieJar : CookieJar {
    private val cookiesByKey = ConcurrentHashMap<CookieKey, Cookie>()

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
      val now = System.currentTimeMillis()
      for (c in cookies) {
        val key = CookieKey(c.domain.lowercase(), c.path, c.name)
        if (c.expiresAt <= now || c.value.isEmpty() || c.value.equals("deleted", ignoreCase = true)) {
          cookiesByKey.remove(key)
        } else {
          cookiesByKey[key] = c
        }
      }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
      val now = System.currentTimeMillis()
      val out = ArrayList<Cookie>()
      val it = cookiesByKey.entries.iterator()
      while (it.hasNext()) {
        val entry = it.next()
        val c = entry.value
        if (c.expiresAt <= now) {
          it.remove()
        } else if (c.matches(url)) {
          out.add(c)
        }
      }
      return out
    }

    fun hasCookieNamed(name: String): Boolean {
      val now = System.currentTimeMillis()
      return cookiesByKey.values.any { it.name == name && it.expiresAt > now && it.value.isNotEmpty() }
    }

    fun snapshotPairs(): Map<String, String> {
      val now = System.currentTimeMillis()
      val result = LinkedHashMap<String, String>()
      // Prefer broader `.douyu.com` / root path cookies when multiple cookies share a name.
      val sorted = cookiesByKey.values
        .filter { it.expiresAt > now && it.value.isNotEmpty() && !it.value.equals("deleted", ignoreCase = true) }
        .sortedWith(compareBy<Cookie>({ it.domain.length }, { it.path.length }))
      for (c in sorted) {
        result[c.name] = c.value
      }
      return result
    }
  }

  private data class QrSession(
    val cookieJar: SessionCookieJar,
    val createdAtElapsedMs: Long,
  )

  private val qrSessions = ConcurrentHashMap<String, QrSession>()

  private fun clientForJar(jar: CookieJar): OkHttpClient {
    return SharedOkHttp.baseClient.newBuilder()
      .cookieJar(jar)
      .followRedirects(true)
      // Never downgrade HTTPS auth callbacks carrying SessionCookieJar to cleartext HTTP.
      .followSslRedirects(false)
      .build()
  }

  private fun isTrustedDouyuHost(host: String): Boolean {
    val h = host.trim().lowercase()
    return h == "douyu.com" || h.endsWith(".douyu.com")
  }

  private fun trimQrSessions(nowElapsedMs: Long) {
    val cutoff = nowElapsedMs - SESSION_TTL_MS
    qrSessions.entries.removeIf { it.value.createdAtElapsedMs < cutoff }
    if (qrSessions.size <= MAX_QR_SESSIONS) return
    val toRemove = (qrSessions.size - MAX_QR_SESSIONS).coerceAtLeast(1)
    qrSessions.entries
      .sortedBy { it.value.createdAtElapsedMs }
      .take(toRemove)
      .forEach { qrSessions.remove(it.key, it.value) }
  }

  suspend fun generateQrCode(): DouyuQrCode = withContext(Dispatchers.IO) {
    val jar = SessionCookieJar()
    val client = clientForJar(jar)
    val form = FormBody.Builder()
      .add("client_id", "1")
      .build()
    val req = Request.Builder()
      .url("https://passport.douyu.com/scan/generateCode")
      .post(form)
      .header("User-Agent", UA)
      .header("Referer", LOGIN_REFERER)
      .header("Origin", "https://passport.douyu.com")
      .build()

    val bodyText = client.newCall(req).awaitCancellable().use { resp ->
      if (!resp.isSuccessful) error("斗鱼二维码请求失败: HTTP ${resp.code}")
      resp.body?.string().orEmpty()
    }
    val root = json.parseToJsonElement(bodyText).asJsonObjectOrNull() ?: error("斗鱼二维码返回格式错误")
    val err = root["error"].asIntOrNull() ?: -1
    if (err != 0) {
      val msg = root["msg"].asStringOrNull() ?: "error=$err"
      error("斗鱼二维码生成失败: $msg")
    }
    val data = root["data"].asJsonObjectOrNull() ?: error("斗鱼二维码返回为空")
    val qrUrl = data["url"].asStringOrNull()?.trim().orEmpty()
    val code = data["code"].asStringOrNull()?.trim().orEmpty()
    if (qrUrl.isBlank() || code.isBlank()) error("斗鱼二维码内容缺失")

    val now = SystemClock.elapsedRealtime()
    qrSessions[code] = QrSession(cookieJar = jar, createdAtElapsedMs = now)
    trimQrSessions(now)
    DouyuQrCode(url = qrUrl, code = code)
  }

  suspend fun pollQrCode(code: String): DouyuQrPollResult = withContext(Dispatchers.IO) {
    val nowElapsed = SystemClock.elapsedRealtime()
    val session = qrSessions.computeIfAbsent(code) {
      QrSession(SessionCookieJar(), nowElapsed)
    }
    trimQrSessions(nowElapsed)
    val jar = session.cookieJar
    val client = clientForJar(jar)

    val ts = System.currentTimeMillis()
    val url = "https://passport.douyu.com/japi/scan/auth".toHttpUrl().newBuilder()
      .addQueryParameter("time", ts.toString())
      .addQueryParameter("code", code)
      .build()
    val req = Request.Builder()
      .url(url)
      .get()
      .header("User-Agent", UA)
      .header("Referer", LOGIN_REFERER)
      .build()

    val (httpOk, httpCode, bodyText) = client.newCall(req).awaitCancellable().use { resp ->
      Triple(resp.isSuccessful, resp.code, resp.body?.string().orEmpty())
    }
    if (!httpOk) {
      return@withContext DouyuQrPollResult(
        status = DouyuQrStatus.Failed,
        message = "轮询状态异常 (HTTP $httpCode)",
      )
    }
    val root = runCatching { json.parseToJsonElement(bodyText).asJsonObjectOrNull() }.getOrNull()
      ?: return@withContext DouyuQrPollResult(status = DouyuQrStatus.Waiting)

    val err = root["error"].asIntOrNull() ?: -2
    val msg = root["msg"].asStringOrNull()

    when (err) {
      -2 -> DouyuQrPollResult(status = DouyuQrStatus.Waiting, message = msg)
      1 -> DouyuQrPollResult(status = DouyuQrStatus.Scanned, message = msg)
      -1 -> {
        qrSessions.remove(code)
        DouyuQrPollResult(status = DouyuQrStatus.Expired, message = msg ?: "二维码已过期")
      }
      0 -> {
        val dataObj = root["data"].asJsonObjectOrNull()
        val callbackUrlRaw = dataObj?.get("url").asStringOrNull()?.trim().orEmpty()
        if (callbackUrlRaw.isNotBlank()) {
          val normalizedCallback = when {
            callbackUrlRaw.startsWith("https://", ignoreCase = true) -> callbackUrlRaw
            callbackUrlRaw.startsWith("http://", ignoreCase = true) -> "https://" + callbackUrlRaw.substring(7)
            callbackUrlRaw.startsWith("//") -> "https:$callbackUrlRaw"
            else -> "https://passport.douyu.com/${callbackUrlRaw.trimStart('/')}"
          }
          val parsedCb = normalizedCallback.toHttpUrlOrNull()
          if (parsedCb == null || !parsedCb.isHttps || !isTrustedDouyuHost(parsedCb.host)) {
            AppLog.w("CatTV-DouyuAuth", "blocked untrusted callback host=${parsedCb?.host}")
          } else {
            val finalCallbackUrl = if (parsedCb.queryParameter("callback") != null) {
              parsedCb
            } else {
              parsedCb.newBuilder().addQueryParameter("callback", "appClient_json_callback").build()
            }
            suspendRunCatching {
              val cbReq = Request.Builder()
                .url(finalCallbackUrl)
                .get()
                .header("User-Agent", UA)
                .header("Referer", LOGIN_REFERER)
                .build()
              client.newCall(cbReq).awaitCancellable().use { resp ->
                resp.body?.string()
              }
            }.onFailure { e ->
              AppLog.w("CatTV-DouyuAuth", "callback exchange error: ${e.message}")
            }
          }
        }

        // Also touch www.douyu.com once if dy_did was not yet set so we get a real device id bound to the account.
        if (!jar.hasCookieNamed("dy_did")) {
          suspendRunCatching {
            val homeReq = Request.Builder()
              .url("https://www.douyu.com/betard/9999")
              .get()
              .header("User-Agent", UA)
              .header("Referer", "https://www.douyu.com/")
              .build()
            client.newCall(homeReq).awaitCancellable().use { it.body?.close() }
          }
        }

        qrSessions.remove(code)
        val captured = jar.snapshotPairs()
        AppLog.i("CatTV-DouyuAuth", "QR login confirmed, captured ${captured.size} cookies: keys=${captured.keys}")
        if (captured.isNotEmpty()) {
          cookieStore.mergeFromPairs(captured)
          onSessionUpdated()
          DouyuQrPollResult(status = DouyuQrStatus.Confirmed, message = "登录成功")
        } else {
          DouyuQrPollResult(status = DouyuQrStatus.Failed, message = "扫码成功但未获取到登录 Cookie，请尝试手动粘贴 Cookie")
        }
      }
      else -> {
        qrSessions.remove(code)
        DouyuQrPollResult(status = DouyuQrStatus.Failed, message = msg ?: "登录失败 (error=$err)")
      }
    }
  }

  private companion object {
    const val MAX_QR_SESSIONS = 8
    const val SESSION_TTL_MS = 10 * 60_000L
    const val LOGIN_REFERER = "https://passport.douyu.com/member/login"
    const val UA =
      "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"
  }
}
