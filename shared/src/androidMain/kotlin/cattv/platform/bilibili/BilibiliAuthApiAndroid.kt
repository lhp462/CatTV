package cattv.platform.bilibili

import cattv.repo.BilibiliQrCode
import cattv.repo.BilibiliQrPollResult
import cattv.repo.BilibiliQrStatus
import cattv.util.asJsonObjectOrNull
import cattv.util.asLongOrNull
import cattv.util.asStringOrNull
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.headers
import io.ktor.client.request.parameter
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.Url
import io.ktor.http.isSuccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

class BilibiliAuthApiAndroid(
  private val client: HttpClient,
  private val cookieStore: BilibiliCookieStoreAndroid,
) {
  private val json = Json { ignoreUnknownKeys = true; isLenient = true }

  suspend fun generateQrCode(): BilibiliQrCode = withContext(Dispatchers.IO) {
    val resp = client.get("https://passport.bilibili.com/x/passport-login/web/qrcode/generate") {
      headers { set("User-Agent", "Mozilla/5.0") }
    }
    if (!resp.status.isSuccess()) error("B站二维码请求失败: HTTP ${resp.status.value}")
    val text = resp.bodyAsText()
    val root = json.parseToJsonElement(text).asJsonObjectOrNull() ?: error("B站二维码响应格式错误")
    val data = root["data"].asJsonObjectOrNull()
    val qrUrl = data?.get("url").asStringOrNull().orEmpty()
    val key = data?.get("qrcode_key").asStringOrNull().orEmpty()
    if (qrUrl.isBlank() || key.isBlank()) error("B站二维码生成失败")
    BilibiliQrCode(url = qrUrl, qrcodeKey = key)
  }

  suspend fun pollQrCode(qrcodeKey: String): BilibiliQrPollResult = withContext(Dispatchers.IO) {
    val resp: HttpResponse = client.get("https://passport.bilibili.com/x/passport-login/web/qrcode/poll") {
      parameter("qrcode_key", qrcodeKey)
      headers { set("User-Agent", "Mozilla/5.0") }
    }
    if (!resp.status.isSuccess()) {
      return@withContext BilibiliQrPollResult(
        status = BilibiliQrStatus.Failed,
        message = "轮询状态异常 (HTTP ${resp.status.value})",
      )
    }
    val text = resp.bodyAsText()
    val root = json.parseToJsonElement(text).asJsonObjectOrNull()
      ?: return@withContext BilibiliQrPollResult(status = BilibiliQrStatus.Waiting)
    val data = root["data"].asJsonObjectOrNull()
    val code = data?.get("code").asLongOrNull() ?: -1L
    val message = data?.get("message").asStringOrNull()

    val status = when (code) {
      86101L -> BilibiliQrStatus.Waiting
      86090L -> BilibiliQrStatus.Scanned
      86038L -> BilibiliQrStatus.Expired
      0L -> BilibiliQrStatus.Confirmed
      else -> BilibiliQrStatus.Failed
    }

    if (status == BilibiliQrStatus.Confirmed) {
      val setCookie = resp.headers.getAll("Set-Cookie").orEmpty()
      if (setCookie.isNotEmpty()) {
        cookieStore.mergeFromSetCookieHeaders(setCookie)
      }
      // Fallback: extract auth cookies from data.url query params if Set-Cookie headers were omitted.
      if (!cookieStore.isLoggedIn()) {
        val redirectUrl = data?.get("url").asStringOrNull()?.trim().orEmpty()
        if (redirectUrl.isNotBlank()) {
          runCatching {
            val params = Url(redirectUrl).parameters
            val pairs = buildList {
              for (name in listOf("SESSDATA", "bili_jct", "DedeUserID", "DedeUserID__ckMd5")) {
                val v = params[name]?.trim()
                if (!v.isNullOrBlank()) add("$name=$v")
              }
            }
            if (pairs.isNotEmpty()) {
              cookieStore.mergeFromCookieHeader(pairs.joinToString("; "))
            }
          }
        }
      }
      if (!cookieStore.isLoggedIn()) {
        return@withContext BilibiliQrPollResult(
          status = BilibiliQrStatus.Failed,
          message = "扫码确认成功但未获取到 SESSDATA，请尝试网页登录",
        )
      }
    }

    BilibiliQrPollResult(status = status, message = message)
  }
}

