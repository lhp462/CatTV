package cattv.sync

import cattv.net.getLanSyncHttpClient
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentLength
import io.ktor.http.isSuccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

object LanSyncClient {
  private val json = Json {
    ignoreUnknownKeys = true
    isLenient = true
  }

  suspend fun fetchManifest(baseUrl: String, token: String): LanSyncManifest {
    val body = fetchAuthorizedBody(baseUrl = baseUrl, path = LAN_SYNC_HTTP_PATH, token = token)
    val manifest = withContext(Dispatchers.Default) {
      json.decodeFromString(LanSyncManifest.serializer(), body)
    }
    require(manifest.kind == LAN_SYNC_KIND && manifest.version == LAN_SYNC_VERSION) {
      "同步协议不兼容（kind=${manifest.kind}, version=${manifest.version}）。"
    }
    return manifest
  }

  suspend fun fetchPayload(baseUrl: String, token: String): LanSyncPayload {
    val body = fetchAuthorizedBody(baseUrl = baseUrl, path = LAN_SYNC_PAYLOAD_PATH, token = token)
    val payload = withContext(Dispatchers.Default) {
      json.decodeFromString(LanSyncPayload.serializer(), body)
    }
    require(payload.kind == LAN_SYNC_KIND && payload.version == LAN_SYNC_VERSION) {
      "同步数据协议不兼容（kind=${payload.kind}, version=${payload.version}）。"
    }
    return payload
  }

  private suspend fun fetchAuthorizedBody(baseUrl: String, path: String, token: String): String {
    val client = getLanSyncHttpClient()
    val url = "$baseUrl$path"

    // Prefer Authorization: Bearer so pairing tokens never leak in URLs/logs.
    var fallbackToQuery = false
    val primaryBody = client.prepareGet(url) {
      header(HttpHeaders.Authorization, "Bearer $token")
    }.execute { response ->
      if (response.status == HttpStatusCode.Unauthorized && response.headers["X-CatTV-Sync-Auth"] != "bearer") {
        // Legacy desktop CatTV server only inspects `?token=`; fall back once for compatibility.
        fallbackToQuery = true
        return@execute null
      }
      ensureSuccess(response)
      readBoundedUtf8Text(response, LAN_SYNC_MAX_BODY_BYTES)
    }
    if (primaryBody != null) return primaryBody

    if (fallbackToQuery) {
      return client.prepareGet(url) {
        parameter("token", token)
      }.execute { response ->
        ensureSuccess(response)
        readBoundedUtf8Text(response, LAN_SYNC_MAX_BODY_BYTES)
      }
    }
    throw IllegalStateException("同步请求失败。")
  }

  private fun ensureSuccess(response: HttpResponse) {
    if (response.status.isSuccess()) return
    val message = when (response.status) {
      HttpStatusCode.Unauthorized -> "同步认证失败 (HTTP 401)，请核对 6 位配对码或重新扫码。"
      HttpStatusCode.Forbidden -> "同步请求被拒绝 (HTTP 403)，请确认设备处于同一局域网。"
      HttpStatusCode.TooManyRequests -> "错误次数过多，共享端已自动锁定，请在共享端重新开启。"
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
