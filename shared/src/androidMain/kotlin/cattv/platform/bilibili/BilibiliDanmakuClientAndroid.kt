package cattv.platform.bilibili

import android.os.SystemClock
import cattv.net.SharedOkHttp
import cattv.repo.DanmakuMessage
import cattv.util.AppLog
import cattv.util.ReusableZlibInflater
import cattv.util.suspendRunCatching
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.headers
import io.ktor.client.statement.bodyAsText
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

class BilibiliDanmakuClientAndroid(
  private val httpClient: HttpClient,
  private val cookieProvider: () -> String?,
  private val okHttp: OkHttpClient = SharedOkHttp.wsClient,
) {
  companion object {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val DANMU_MSG_BYTES = "DANMU_MSG".encodeToByteArray()

    // https://github.com/SocialSisterYi/bilibili-API-collect (WBI signature)
    // kept aligned with CatTV-heroui src-tauri/src/platforms/bilibili/auth.rs
    private val MIXIN_KEY_ENC_TAB = intArrayOf(
      46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35,
      27, 43, 5, 49, 33, 9, 42, 19, 29, 28, 14, 39, 12, 38, 41, 13,
      37, 48, 7, 16, 24, 55, 40, 61, 26, 17, 0, 1, 60, 51, 30, 4,
      22, 25, 54, 21, 56, 59, 6, 63, 57, 62, 11, 36, 20, 34, 44, 52,
    )

    private data class NavInfo(
      val imgKey: String,
      val subKey: String,
      val mid: Long?,
    )

    private data class CachedNavEntry(
      val nav: NavInfo,
      val cookieHash: Int,
      val cookieLen: Int,
      val cachedAtElapsedMs: Long,
    )

    private const val NAV_CACHE_TTL_MS = 6 * 60 * 60 * 1000L

    @Volatile private var cachedNavEntry: CachedNavEntry? = null
  }

  private data class DanmuInfo(
    val roomId: Int,
    val uid: Long,
    val token: String,
    val endpoints: List<Endpoint>,
  )

  private data class Endpoint(
    val host: String,
    val wssPort: Int,
  )

  private fun takeFilename(url: String): String? {
    val slash = url.lastIndexOf('/')
    if (slash < 0) return null
    val tail = url.substring(slash + 1)
    val dot = tail.lastIndexOf('.')
    if (dot <= 0) return null
    return tail.substring(0, dot)
  }

  private fun md5Hex(s: String): String {
    val bytes = MessageDigest.getInstance("MD5").digest(s.encodeToByteArray())
    val sb = StringBuilder(bytes.size * 2)
    for (b in bytes) sb.append(String.format("%02x", b))
    return sb.toString()
  }

  private fun urlEncodedWbiComponent(input: String): String {
    val out = StringBuilder(input.length + 16)
    for (ch in input) {
      when {
        ch.isLetterOrDigit() || ch == '-' || ch == '_' || ch == '.' || ch == '~' -> out.append(ch)
        ch == '!' || ch == '\'' || ch == '(' || ch == ')' || ch == '*' -> Unit // skip
        else -> {
          val bytes = ch.toString().encodeToByteArray()
          for (b in bytes) out.append(String.format("%%%02X", b.toInt() and 0xFF))
        }
      }
    }
    return out.toString()
  }

  private fun getMixinKey(orig: String): String {
    val bytes = orig.encodeToByteArray()
    val take = min(32, MIXIN_KEY_ENC_TAB.size)
    val sb = StringBuilder(32)
    for (i in 0 until take) {
      val idx = MIXIN_KEY_ENC_TAB[i]
      val b = bytes.getOrNull(idx) ?: 0
      sb.append((b.toInt() and 0xFF).toChar())
    }
    return sb.toString()
  }

  private suspend fun getNavInfo(): NavInfo {
    val now = SystemClock.elapsedRealtime()
    val cookie = cookieProvider()?.trim().orEmpty()
    val cookieHash = cookie.hashCode()
    val cookieLen = cookie.length
    val cached = cachedNavEntry
    if (
      cached != null &&
      cached.cookieHash == cookieHash &&
      cached.cookieLen == cookieLen &&
      now - cached.cachedAtElapsedMs < NAV_CACHE_TTL_MS
    ) {
      return cached.nav
    }

    val url = "https://api.bilibili.com/x/web-interface/nav"
    val text = httpClient.get(url) {
      headers {
        append("User-Agent", "Mozilla/5.0 (X11; Linux x86_64; rv:138.0) Gecko/20100101 Firefox/138.0")
        append("Referer", "https://www.bilibili.com/")
        if (cookie.isNotEmpty()) append("Cookie", cookie)
      }
    }.bodyAsText()

    val root = json.parseToJsonElement(text).jsonObject
    val data = root["data"]?.jsonObject ?: error("B站 nav data 为空")
    val mid = data["mid"]?.jsonPrimitive?.content?.toLongOrNull()
    val wbi = data["wbi_img"]?.jsonObject ?: error("B站 nav wbi_img 为空")
    val imgUrl = wbi["img_url"]?.jsonPrimitive?.content?.trim().orEmpty()
    val subUrl = wbi["sub_url"]?.jsonPrimitive?.content?.trim().orEmpty()
    val imgKey = takeFilename(imgUrl) ?: error("B站 img_key 解析失败")
    val subKey = takeFilename(subUrl) ?: error("B站 sub_key 解析失败")
    val nav = NavInfo(imgKey = imgKey, subKey = subKey, mid = mid)

    cachedNavEntry = CachedNavEntry(
      nav = nav,
      cookieHash = cookieHash,
      cookieLen = cookieLen,
      cachedAtElapsedMs = SystemClock.elapsedRealtime(),
    )
    return nav
  }

  private suspend fun signedWbiQuery(params: List<Pair<String, String>>): Pair<String, Long?> {
    val nav = getNavInfo()
    val mixinKey = getMixinKey(nav.imgKey + nav.subKey)
    val wts = (System.currentTimeMillis() / 1000L).toString()

    val all = (params + ("wts" to wts)).sortedBy { it.first }
    val query = all.joinToString("&") { (k, v) ->
      "${urlEncodedWbiComponent(k)}=${urlEncodedWbiComponent(v)}"
    }
    val wRid = md5Hex(query + mixinKey)
    return "$query&w_rid=$wRid" to nav.mid
  }

  private suspend fun fetchDanmuInfo(roomId: String): DanmuInfo {
    val (query, navMid) = signedWbiQuery(
      listOf(
        "id" to roomId,
        "type" to "0",
        "web_location" to "444.8",
      ),
    )
    val url = "https://api.live.bilibili.com/xlive/web-room/v1/index/getDanmuInfo?$query"
    val cookie = cookieProvider()?.trim().orEmpty()
    val text = httpClient.get(url) {
      headers {
        append("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36")
        append("Referer", "https://live.bilibili.com/")
        if (cookie.isNotEmpty()) append("Cookie", cookie)
      }
    }.bodyAsText()

    val root = json.parseToJsonElement(text).jsonObject
    val code = root["code"]?.jsonPrimitive?.content?.toIntOrNull() ?: -1
    if (code != 0) {
      val msg = root["message"]?.jsonPrimitive?.content
      AppLog.w("CatTV-Bilibili", "getDanmuInfo failed code=$code msg=$msg roomId=$roomId")
      error("B站弹幕参数获取失败(code=$code)")
    }

    val data = root["data"]?.jsonObject ?: error("B站弹幕参数为空")
    val token = data["token"]?.jsonPrimitive?.content?.trim().orEmpty()
    val realRoomId = data["roomid"]?.jsonPrimitive?.content?.toIntOrNull() ?: roomId.toIntOrNull() ?: 0

    val hostList = data["host_list"]?.jsonArray ?: JsonArray(emptyList())
    val endpoints =
      hostList.asSequence()
        .mapNotNull { it.jsonObject }
        .mapNotNull { obj ->
          val host = obj["host"]?.jsonPrimitive?.content?.trim().orEmpty()
          val port = obj["wss_port"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0
          if (host.isBlank() || port <= 0) null else Endpoint(host = host, wssPort = port)
        }
        .distinctBy { "${it.host}:${it.wssPort}" }
        .sortedWith(compareBy<Endpoint>({ if (it.wssPort == 443) 0 else 1 }, { it.host }))
        .toList()
    if (token.isBlank()) error("B站弹幕 token 为空")

    val resolvedEndpoints = endpoints.ifEmpty { listOf(Endpoint(host = "broadcastlv.chat.bilibili.com", wssPort = 443)) }
    val uid = navMid ?: 0L
    return DanmuInfo(roomId = realRoomId, uid = uid, token = token, endpoints = resolvedEndpoints)
  }

  private fun buildPacket(op: Int, body: ByteArray = ByteArray(0), ver: Int = 1, seq: Int = 1): ByteArray {
    val packetLen = 16 + body.size
    val buf = ByteBuffer.allocate(packetLen).order(ByteOrder.BIG_ENDIAN)
    buf.putInt(packetLen)
    buf.putShort(16)
    buf.putShort(ver.toShort())
    buf.putInt(op)
    buf.putInt(seq)
    buf.put(body)
    return buf.array()
  }

  private fun readInt32BE(bytes: ByteArray, offset: Int): Int {
    return ((bytes[offset].toInt() and 0xFF) shl 24) or
      ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
      ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
      (bytes[offset + 3].toInt() and 0xFF)
  }

  private fun readUInt16BE(bytes: ByteArray, offset: Int): Int {
    return ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)
  }

  private inline fun forEachPacketSlice(
    bytes: ByteArray,
    limit: Int,
    onPacket: (ver: Int, op: Int, bodyOffset: Int, bodyLen: Int) -> Unit,
  ) {
    var offset = 0
    while (offset <= limit - 16) {
      val len = readInt32BE(bytes, offset)
      if (len < 16 || len > limit - offset) break
      val headerLen = readUInt16BE(bytes, offset + 4)
      val ver = readUInt16BE(bytes, offset + 6)
      val op = readInt32BE(bytes, offset + 8)
      val bodyStart = offset + headerLen
      val bodyEnd = offset + len
      if (headerLen <= len && bodyStart in offset..bodyEnd && bodyEnd <= limit) {
        onPacket(ver, op, bodyStart, bodyEnd - bodyStart)
      }
      offset += len
    }
  }

  private fun containsAsciiToken(buf: ByteArray, offset: Int, length: Int, token: ByteArray): Boolean {
    val tokenLen = token.size
    if (length < tokenLen) return false
    val first = token[0]
    val lastStart = offset + length - tokenLen
    var i = offset
    while (i <= lastStart) {
      if (buf[i] == first) {
        var matched = true
        for (j in 1 until tokenLen) {
          if (buf[i + j] != token[j]) {
            matched = false
            break
          }
        }
        if (matched) return true
      }
      i += 1
    }
    return false
  }

  private fun decodeChatMessageSliceOrNull(buf: ByteArray, offset: Int, length: Int, roomId: String): DanmakuMessage? {
    if (length <= 12) return null
    // Zero-allocation byte-slice prefilter: skip UTF-8 String & JsonObject allocation for ~85% non-chat packets.
    if (!containsAsciiToken(buf, offset, length, DANMU_MSG_BYTES)) return null
    val rawStr = runCatching { String(buf, offset, length, Charsets.UTF_8) }.getOrNull() ?: return null
    val root = runCatching { json.parseToJsonElement(rawStr).jsonObject }.getOrNull() ?: return null
    val cmd = root["cmd"]?.jsonPrimitive?.content?.orEmpty() ?: return null
    if (!cmd.startsWith("DANMU_MSG")) return null

    val info = root["info"] as? JsonArray ?: return null
    val content = info.getOrNull(1)?.jsonPrimitive?.content?.trim().orEmpty()
    val user = (info.getOrNull(2) as? JsonArray)?.getOrNull(1)?.jsonPrimitive?.content?.trim().orEmpty()
    if (content.isBlank()) return null
    return DanmakuMessage(roomId = roomId, user = user.ifBlank { "匿名" }, content = content)
  }

  private fun cookieFlagsForLog(cookieHeader: String?): String {
    val raw = cookieHeader?.lowercase().orEmpty()
    val hasSessdata = raw.contains("sessdata=")
    val hasBiliJct = raw.contains("bili_jct=")
    return "sess=$hasSessdata jct=$hasBiliJct len=${cookieHeader?.length ?: 0}"
  }

  fun observe(roomId: String): Flow<DanmakuMessage> = callbackFlow {
    val socketRef = AtomicReference<WebSocket?>(null)
    val zlibInflater = ReusableZlibInflater(nowrap = false, initialCapacity = 32 * 1024)
    val heartbeatPacket = ByteString.of(*buildPacket(op = 2, body = ByteArray(0), ver = 1, seq = 1))

    val job = launch(Dispatchers.IO) {
      var backoffMs = 1_200L
      while (isActive) {
        val info = suspendRunCatching { fetchDanmuInfo(roomId) }
          .onFailure { AppLog.e("CatTV-Bilibili", "fetch danmu info failed roomId=$roomId", it) }
          .getOrNull()

        if (info == null) {
          delay(backoffMs)
          backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
          continue
        }

        val authJson =
          // protover=1 requests plain JSON (avoid zlib/brotli differences across regions).
          """{"uid":${info.uid.coerceAtLeast(0L)},"roomid":${info.roomId},"protover":1,"platform":"web","type":2,"key":"${info.token}"}""".encodeToByteArray()
        val authPacket = ByteString.of(*buildPacket(op = 7, body = authJson, ver = 1, seq = 1))

        val connectedOnce = AtomicBoolean(false)
        val healthySession = AtomicBoolean(false)

        for (ep in info.endpoints) {
          if (!isActive) break
          val wsUrl = if (ep.wssPort == 443) "wss://${ep.host}/sub" else "wss://${ep.host}:${ep.wssPort}/sub"
          val cookieForWs = cookieProvider()?.trim().orEmpty()
          AppLog.i(
            "CatTV-Bilibili",
            "danmaku ws connecting url=$wsUrl roomId=$roomId(real=${info.roomId}) cookie(${cookieFlagsForLog(cookieForWs)})",
          )

          val sessionClosed = CompletableDeferred<Throwable?>()
          val authOk = AtomicBoolean(false)

          val reqBuilder = Request.Builder()
            .url(wsUrl)
            .addHeader("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36")
            .addHeader("Referer", "https://live.bilibili.com/")
            .addHeader("Origin", "https://live.bilibili.com")
          if (cookieForWs.isNotEmpty()) {
            reqBuilder.addHeader("Cookie", cookieForWs)
          }
          val req = reqBuilder.build()

          val listener = object : WebSocketListener() {
            var msgCount = 0

            override fun onOpen(webSocket: WebSocket, response: Response) {
              if (!isActive || sessionClosed.isCompleted) {
                runCatching { webSocket.close(1000, "cancelled") }
                sessionClosed.complete(null)
                return
              }
              socketRef.set(webSocket)
              connectedOnce.set(true)
              AppLog.i("CatTV-Bilibili", "danmaku ws opened roomId=$roomId url=$wsUrl")
              webSocket.send(authPacket)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
              val raw = bytes.toByteArray()
              forEachPacketSlice(raw, raw.size) { ver, op, bodyOff, bodyLen ->
                when (op) {
                  8 -> {
                    authOk.set(true)
                    healthySession.set(true)
                    AppLog.i("CatTV-Bilibili", "danmaku auth ok roomId=$roomId ver=$ver bodyLen=$bodyLen")
                  }
                  5 -> {
                    msgCount++
                    if (msgCount == 1 || msgCount % 50 == 0) {
                      AppLog.i("CatTV-Bilibili", "danmaku messages received roomId=$roomId count=$msgCount ver=$ver bodyLen=$bodyLen")
                    }
                    if (ver == 2) {
                      zlibInflater.inflateZlib(raw, bodyOff, bodyLen) { inflatedBuf, inflatedLen ->
                        forEachPacketSlice(inflatedBuf, inflatedLen) { _, innerOp, innerOff, innerLen ->
                          if (innerOp == 5) {
                            decodeChatMessageSliceOrNull(inflatedBuf, innerOff, innerLen, roomId)?.let(::trySend)
                          }
                        }
                      }
                    } else {
                      decodeChatMessageSliceOrNull(raw, bodyOff, bodyLen, roomId)?.let(::trySend)
                    }
                  }
                }
              }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
              runCatching { webSocket.close(code, reason) }
              sessionClosed.complete(null)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
              if (isActive && !sessionClosed.isCompleted) {
                AppLog.e("CatTV-Bilibili", "bilibili danmaku ws failure roomId=$roomId url=$wsUrl", t)
              }
              sessionClosed.complete(t)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
              AppLog.w("CatTV-Bilibili", "danmaku ws closed roomId=$roomId url=$wsUrl code=$code reason=$reason")
              sessionClosed.complete(null)
            }
          }

          val socket = okHttp.newWebSocket(req, listener)
          socketRef.set(socket)

          val heartbeatJob = launch(Dispatchers.IO) {
            while (isActive && !sessionClosed.isCompleted) {
              delay(30_000)
              if (sessionClosed.isCompleted) break
              val s = socketRef.get() ?: break
              if (s != socket) break
              val ok = runCatching { s.send(heartbeatPacket) }.getOrDefault(false)
              if (!ok) {
                sessionClosed.complete(null)
                break
              }
            }
          }

          try {
            sessionClosed.await()
          } catch (ce: CancellationException) {
            throw ce
          } finally {
            heartbeatJob.cancel()
            if (socketRef.compareAndSet(socket, null)) {
              runCatching { socket.close(1000, "reconnect") }
            }
          }

          if (authOk.get()) {
            // This endpoint worked. Break endpoint loop and refresh DanmuInfo/token on next reconnect.
            break
          }
        }

        backoffMs = when {
          healthySession.get() -> 1_200L
          connectedOnce.get() -> 1_600L
          else -> (backoffMs * 2).coerceAtMost(30_000L)
        }
        if (!isActive) break
        delay(backoffMs)
      }
    }

    awaitClose {
      runCatching { socketRef.getAndSet(null)?.close(1000, "close") }
      job.cancel()
      zlibInflater.close()
    }
  }
}
