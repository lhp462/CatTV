package cattv.sync

import cattv.net.getLanSyncHttpClient
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentLength
import io.ktor.http.isSuccess
import kotlinx.serialization.json.Json

object LanSyncClient {
  private val json = Json {
    ignoreUnknownKeys = true
    isLenient = true
  }

  suspend fun fetchManifest(baseUrl: String, token: String): LanSyncManifest {
    val client = getLanSyncHttpClient()
    return client.prepareGet("$baseUrl$LAN_SYNC_HTTP_PATH") {
      parameter("token", token)
    }.execute { response ->
      ensureSuccess(response)
      val body = readBoundedUtf8Text(response, LAN_SYNC_MAX_BODY_BYTES)
      json.decodeFromString(LanSyncManifest.serializer(), body)
    }
  }

  suspend fun fetchPayload(baseUrl: String, token: String): LanSyncPayload {
    val client = getLanSyncHttpClient()
    return client.prepareGet("$baseUrl$LAN_SYNC_PAYLOAD_PATH") {
      parameter("token", token)
    }.execute { response ->
      ensureSuccess(response)
      val body = readBoundedUtf8Text(response, LAN_SYNC_MAX_BODY_BYTES)
      json.decodeFromString(LanSyncPayload.serializer(), body)
    }
  }

  private fun ensureSuccess(response: HttpResponse) {
    if (response.status.isSuccess()) return
    val message = when (response.status) {
      HttpStatusCode.Unauthorized -> "同步认证失败 (HTTP 401)，请核对 Token 或重新扫码。"
      HttpStatusCode.Forbidden -> "同步请求被拒绝 (HTTP 403)，请确认设备处于同一局域网。"
      else -> "同步请求失败 (HTTP ${response.status.value} ${response.status.description})。"
    }
    throw IllegalStateException(message)
  }

  private suspend fun readBoundedUtf8Text(response: HttpResponse, maxBytes: Int): String {
    val declaredLen = response.contentLength()
    if (declaredLen != null && declaredLen > maxBytes) {
      throw IllegalStateException("同步数据过大（${declaredLen} 字节，上限 ${maxBytes} 字节）。")
    }
    val channel = response.bodyAsChannel()
    val chunk = ByteArray(8 * 1024)
    val initialCap = declaredLen?.toInt()?.coerceIn(1024, maxBytes) ?: (16 * 1024)
    var out = ByteArray(initialCap)
    var total = 0
    while (!channel.isClosedForRead) {
      val read = channel.readAvailable(chunk, 0, chunk.size)
      if (read < 0) break
      if (read == 0) continue
      if (read > maxBytes - total) {
        channel.cancel(IllegalStateException("LAN sync payload exceeded $maxBytes bytes"))
        throw IllegalStateException("同步数据超过上限（最大 ${maxBytes / (1024 * 1024)} MB）。")
      }
      if (total + read > out.size) {
        val nextCap = (out.size * 2).coerceAtLeast(total + read).coerceAtMost(maxBytes)
        out = out.copyOf(nextCap)
      }
      chunk.copyInto(out, destinationOffset = total, startIndex = 0, endIndex = read)
      total += read
    }
    return out.decodeToString(0, total)
  }
}


