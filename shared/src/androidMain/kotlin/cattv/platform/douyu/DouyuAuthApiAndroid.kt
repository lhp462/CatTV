package cattv.platform.douyu

import cattv.net.SharedOkHttp
import cattv.repo.DouyuQrCode
import cattv.repo.DouyuQrPollResult
import cattv.repo.DouyuQrStatus
import cattv.util.AppLog
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.Request

/**
 * Douyu Passport QR login client mirroring Douyu web passport (`passport.douyu.com`):
 * 1. `POST /scan/generateCode` (`client_id=1`) -> returns QR URL & scan `code`
 * 2. `GET /japi/scan/auth?time=<ms>&code=<code>` -> polls scan/confirm state
 * 3. On `error == 0`, executes the callback `data.url` using an accumulating [CookieJar]
 *    so all `.douyu.com` auth cookies (`acf_auth`, `acf_uid`, `acf_ltkid`, `dy_did`, etc.)
 *    across redirect hops are captured and persisted.
 */
class DouyuAuthApiAndroid(
  private val cookieStore: DouyuCookieStoreAndroid,
  private val onSessionUpdated: () -> Unit = {},
) {
  private val json = Json { ignoreUnknownKeys = true; isLenient = true }
  private val sessionCookies = ConcurrentHashMap<String, Cookie>()

  private val cookieJar = object : CookieJar {
    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
      for (c in cookies) {
        if (c.value.isNotEmpty() && c.value != "deleted") {
          sessionCookies[c.name] = c
        }
      }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
      return sessionCookies.values.filter { it.matches(url) }
    }
  }

  private val authClient by lazy {
    SharedOkHttp.baseClient.newBuilder()
      .cookieJar(cookieJar)
      .followRedirects(true)
      .followSslRedirects(true)
      .build()
  }

  private fun JsonElement?.stringValueOrNull(): String? {
    val p = this as? kotlinx.serialization.json.JsonPrimitive ?: return null
    if (p is JsonNull) return null
    return p.content
  }

  suspend fun generateQrCode(): DouyuQrCode = withContext(Dispatchers.IO) {
    sessionCookies.clear()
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

    val bodyText = authClient.newCall(req).execute().use { resp ->
      if (!resp.isSuccessful) error("斗鱼二维码请求失败: HTTP ${resp.code}")
      resp.body?.string().orEmpty()
    }
    val root = json.parseToJsonElement(bodyText).jsonObject
    val err = root["error"]?.jsonPrimitive?.intOrNull ?: -1
    if (err != 0) {
      val msg = root["msg"].stringValueOrNull() ?: "error=$err"
      error("斗鱼二维码生成失败: $msg")
    }
    val data = root["data"]?.jsonObject ?: error("斗鱼二维码返回为空")
    val qrUrl = data["url"].stringValueOrNull()?.trim().orEmpty()
    val code = data["code"].stringValueOrNull()?.trim().orEmpty()
    if (qrUrl.isBlank() || code.isBlank()) error("斗鱼二维码内容缺失")
    DouyuQrCode(url = qrUrl, code = code)
  }

  suspend fun pollQrCode(code: String): DouyuQrPollResult = withContext(Dispatchers.IO) {
    val ts = System.currentTimeMillis()
    val url = "https://passport.douyu.com/japi/scan/auth?time=$ts&code=$code"
    val req = Request.Builder()
      .url(url)
      .get()
      .header("User-Agent", UA)
      .header("Referer", LOGIN_REFERER)
      .build()

    val bodyText = authClient.newCall(req).execute().use { resp ->
      resp.body?.string().orEmpty()
    }
    val root = runCatching { json.parseToJsonElement(bodyText).jsonObject }.getOrNull()
      ?: return@withContext DouyuQrPollResult(status = DouyuQrStatus.Waiting)

    val err = root["error"]?.jsonPrimitive?.intOrNull ?: -2
    val msg = root["msg"].stringValueOrNull()

    when (err) {
      -2 -> DouyuQrPollResult(status = DouyuQrStatus.Waiting, message = msg)
      1 -> DouyuQrPollResult(status = DouyuQrStatus.Scanned, message = msg)
      -1 -> DouyuQrPollResult(status = DouyuQrStatus.Expired, message = msg ?: "二维码已过期")
      0 -> {
        val dataObj = root["data"] as? kotlinx.serialization.json.JsonObject
        val callbackUrlRaw = dataObj?.get("url").stringValueOrNull()?.trim().orEmpty()
        if (callbackUrlRaw.isNotBlank()) {
          val normalizedCallback = when {
            callbackUrlRaw.startsWith("http://") || callbackUrlRaw.startsWith("https://") -> callbackUrlRaw
            callbackUrlRaw.startsWith("//") -> "https:$callbackUrlRaw"
            else -> "https://passport.douyu.com/${callbackUrlRaw.trimStart('/')}"
          }
          val finalCallback = if (normalizedCallback.contains("callback=")) {
            normalizedCallback
          } else {
            val sep = if (normalizedCallback.contains("?")) "&" else "?"
            "${normalizedCallback}${sep}callback=appClient_json_callback"
          }
          runCatching {
            val cbReq = Request.Builder()
              .url(finalCallback)
              .get()
              .header("User-Agent", UA)
              .header("Referer", LOGIN_REFERER)
              .build()
            authClient.newCall(cbReq).execute().use { resp ->
              // Drain body so connection returns cleanly to pool and all Set-Cookie headers are processed.
              resp.body?.string()
            }
          }.onFailure { e ->
            AppLog.w("CatTV-DouyuAuth", "callback exchange error: ${e.message}")
          }
        }

        // Also touch www.douyu.com once if dy_did was not yet set so we get a real device id bound to the account.
        if (!sessionCookies.containsKey("dy_did")) {
          runCatching {
            val homeReq = Request.Builder()
              .url("https://www.douyu.com/betard/9999")
              .get()
              .header("User-Agent", UA)
              .header("Referer", "https://www.douyu.com/")
              .build()
            authClient.newCall(homeReq).execute().use { it.body?.close() }
          }
        }

        val captured = sessionCookies.mapValues { it.value.value }
        AppLog.i("CatTV-DouyuAuth", "QR login confirmed, captured ${captured.size} cookies: keys=${captured.keys}")
        if (captured.isNotEmpty()) {
          cookieStore.mergeFromPairs(captured)
          onSessionUpdated()
          DouyuQrPollResult(status = DouyuQrStatus.Confirmed, message = "登录成功")
        } else {
          DouyuQrPollResult(status = DouyuQrStatus.Failed, message = "扫码成功但未获取到登录 Cookie，请尝试手动粘贴 Cookie")
        }
      }
      else -> DouyuQrPollResult(status = DouyuQrStatus.Failed, message = msg ?: "登录失败 (error=$err)")
    }
  }

  private companion object {
    const val LOGIN_REFERER = "https://passport.douyu.com/member/login"
    const val UA =
      "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"
  }
}
