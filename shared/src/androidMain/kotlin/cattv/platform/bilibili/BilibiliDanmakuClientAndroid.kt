package cattv.platform.bilibili

import android.os.SystemClock
import cattv.net.SharedOkHttp
import cattv.repo.DanmakuMessage
import cattv.util.AppLog
import cattv.util.ReusableZlibInflater
import cattv.util.asIntOrNull
import cattv.util.asJsonArrayOrNull
import cattv.util.asJsonObjectOrNull
import cattv.util.asStringOrNull
import cattv.util.suspendRunCatching
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.headers
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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
  private val wbiSigner: BilibiliWbiSigner = BilibiliWbiSigner(httpClient),
) {
  companion object {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val DANMU_MSG_BYTES = "DANMU_MSG".encodeToByteArray()

    private fun extractCookieValue(cookieHeader: String, key: String): String? {
      if (cookieHeader.isBlank()) return null
      for (part in cookieHeader.split(';')) {
        val trimmed = part.trim()
        val idx = trimmed.indexOf('=')
        if (idx > 0 && trimmed.substring(0, idx).trim().equals(key, ignoreCase = true)) {
          val v = trimmed.substring(idx + 1).trim()
          if (v.isNotEmpty()) return v
        }
      }
      return null
    }
  }

  private data class DanmuInfo(
    val roomId: Int,
    val uid: Long,
    val token: String,
    val buvid: String?,
    val endpoints: List<Endpoint>,
  )

  private data class Endpoint(
    val host: String,
    val wssPort: Int,
  )

  private suspend fun fetchDanmuInfo(roomId: String): DanmuInfo {
    val cookie = cookieProvider()?.trim().orEmpty()
    val (query, navMid) = wbiSigner.signQuery(
      params = listOf(
        "id" to roomId,
        "type" to "0",
        "web_location" to "444.8",
      ),
      cookie = cookie,
    )
    val url = "https://api.live.bilibili.com/xlive/web-room/v1/index/getDanmuInfo?$query"
    val resp = httpClient.get(url) {
      headers {
        set("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36")
        set("Referer", "https://live.bilibili.com/")
        if (cookie.isNotEmpty()) set("Cookie", cookie)
      }
    }
    if (!resp.status.isSuccess()) error("B站弹幕参数请求失败: HTTP ${resp.status.value}")
    val text = resp.bodyAsText()

    val root = json.parseToJsonElement(text).asJsonObjectOrNull() ?: error("B站弹幕参数响应格式错误")
    val code = root["code"].asIntOrNull() ?: -1
    if (code != 0) {
      val msg = root["message"].asStringOrNull()
      if (code == -352 || code == -403) {
        wbiSigner.invalidate()
      }
      AppLog.w("CatTV-Bilibili", "getDanmuInfo failed code=$code msg=$msg roomId=$roomId")
      error("B站弹幕参数获取失败(code=$code)")
    }

    val data = root["data"].asJsonObjectOrNull() ?: error("B站弹幕参数为空")
    val token = data["token"].asStringOrNull()?.trim().orEmpty()
    val realRoomId = data["roomid"].asIntOrNull() ?: roomId.toIntOrNull() ?: 0

    val hostList = data["host_list"].asJsonArrayOrNull() ?: JsonArray(emptyList())
    val endpoints =
      hostList.asSequence()
        .mapNotNull { it.asJsonObjectOrNull() }
        .mapNotNull { obj ->
          val host = obj["host"].asStringOrNull()?.trim().orEmpty()
          val port = obj["wss_port"].asIntOrNull() ?: 0
          if (host.isBlank() || port <= 0) null else Endpoint(host = host, wssPort = port)
        }
        .distinctBy { "${it.host}:${it.wssPort}" }
        .sortedWith(compareBy<Endpoint>({ if (it.wssPort == 443) 0 else 1 }, { it.host }))
        .toList()
    if (token.isBlank()) error("B站弹幕 token 为空")

    val resolvedEndpoints = endpoints.ifEmpty { listOf(Endpoint(host = "broadcastlv.chat.bilibili.com", wssPort = 443)) }
    val uid = navMid ?: 0L
    val buvid = extractCookieValue(cookie, "buvid3")
    return DanmuInfo(roomId = realRoomId, uid = uid, token = token, buvid = buvid, endpoints = resolvedEndpoints)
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
    val root = runCatching { json.parseToJsonElement(rawStr).asJsonObjectOrNull() }.getOrNull() ?: return null
    val cmd = root["cmd"].asStringOrNull() ?: return null
    if (!cmd.startsWith("DANMU_MSG")) return null

    val info = root["info"].asJsonArrayOrNull() ?: return null
    val content = info.getOrNull(1).asStringOrNull()?.trim().orEmpty()
    val user = info.getOrNull(2).asJsonArrayOrNull()?.getOrNull(1).asStringOrNull()?.trim().orEmpty()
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
    val heartbeatRef = AtomicReference<Job?>(null)
    val zlibInflater = ReusableZlibInflater(nowrap = false, initialCapacity = 32 * 1024)
    val heartbeatPacket = ByteString.of(*buildPacket(op = 2, body = ByteArray(0), ver = 1, seq = 1))

    val job = launch(Dispatchers.IO) {
      var backoffMs = 1_200L
      while (isActive) {
        val info = suspendRunCatching { fetchDanmuInfo(roomId) }
          .onFailure { AppLog.e("CatTV-Bilibili", "fetch danmu info failed roomId=$roomId", it) }
          .getOrNull()

        if (info == null) {
          val jittered = (backoffMs * Random.nextDouble(0.8, 1.2)).toLong().coerceAtLeast(600L)
          delay(jittered)
          backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
          continue
        }

        // Safely serialize auth payload via buildJsonObject and include buvid3 when available.
        val authJson = buildJsonObject {
          put("uid", info.uid.coerceAtLeast(0L))
          put("roomid", info.roomId)
          // protover=2 requests zlib compression (widely supported without requiring a Brotli runtime).
          put("protover", 2)
          put("platform", "web")
          put("type", 2)
          put("key", info.token)
          if (!info.buvid.isNullOrBlank()) {
            put("buvid", info.buvid)
          }
        }.toString().encodeToByteArray()
        val authPacket = ByteString.of(*buildPacket(op = 7, body = authJson, ver = 1, seq = 1))

        var sustainedSession = false

        for (ep in info.endpoints) {
          if (!isActive) break
          val wsUrl = if (ep.wssPort == 443) "wss://${ep.host}/sub" else "wss://${ep.host}:${ep.wssPort}/sub"
          val cookieForWs = cookieProvider()?.trim().orEmpty()
          AppLog.i(
            "CatTV-Bilibili",
            "danmaku ws connecting url=$wsUrl roomId=$roomId(real=${info.roomId}) cookie(${cookieFlagsForLog(cookieForWs)})",
          )

          val sessionClosed = CompletableDeferred<Throwable?>()
          val attemptClosed = AtomicBoolean(false)
          val authOk = AtomicBoolean(false)
          val openedAtMs = AtomicLong(0L)
          val lastRecvAtMs = AtomicLong(0L)
          val warnedBrotli = AtomicBoolean(false)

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
              if (!isActive || attemptClosed.get() || sessionClosed.isCompleted) {
                runCatching { webSocket.cancel() }
                sessionClosed.complete(null)
                return
              }
              val now = SystemClock.elapsedRealtime()
              openedAtMs.set(now)
              lastRecvAtMs.set(now)
              AppLog.i("CatTV-Bilibili", "danmaku ws opened roomId=$roomId url=$wsUrl")
              if (!webSocket.send(authPacket)) {
                sessionClosed.complete(null)
                return
              }
              // Launch heartbeat + receive-idle watchdog only AFTER onOpen succeeds.
              val hbJob = this@callbackFlow.launch(Dispatchers.IO) {
                while (isActive && !attemptClosed.get() && !sessionClosed.isCompleted) {
                  delay(30_000L)
                  if (attemptClosed.get() || sessionClosed.isCompleted) break
                  val idleMs = SystemClock.elapsedRealtime() - lastRecvAtMs.get()
                  if (idleMs > 95_000L) {
                    AppLog.w("CatTV-Bilibili", "danmaku receive watchdog idle=${idleMs}ms; reconnecting roomId=$roomId")
                    runCatching { webSocket.cancel() }
                    sessionClosed.complete(null)
                    break
                  }
                  val ok = runCatching { webSocket.send(heartbeatPacket) }.getOrDefault(false)
                  if (!ok) {
                    sessionClosed.complete(null)
                    break
                  }
                }
              }
              heartbeatRef.getAndSet(hbJob)?.cancel()
              if (attemptClosed.get() || sessionClosed.isCompleted) {
                heartbeatRef.getAndSet(null)?.cancel()
              }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
              if (sessionClosed.isCompleted) return
              lastRecvAtMs.set(SystemClock.elapsedRealtime())
              val raw = bytes.toByteArray()
              forEachPacketSlice(raw, raw.size) { ver, op, bodyOff, bodyLen ->
                when (op) {
                  8 -> {
                    authOk.set(true)
                    AppLog.i("CatTV-Bilibili", "danmaku auth ok roomId=$roomId ver=$ver bodyLen=$bodyLen")
                  }
                  5 -> {
                    msgCount++
                    if (msgCount == 1 || msgCount % 50 == 0) {
                      AppLog.d("CatTV-Bilibili", "danmaku messages received roomId=$roomId count=$msgCount ver=$ver bodyLen=$bodyLen")
                    }
                    when (ver) {
                      2 -> {
                        // Extract matched chat messages inside inflater lock, then emit to channel outside lock.
                        val decodedBatch = zlibInflater.inflateZlib(raw, bodyOff, bodyLen) { inflatedBuf, inflatedLen ->
                          val batch = ArrayList<DanmakuMessage>(4)
                          forEachPacketSlice(inflatedBuf, inflatedLen) { _, innerOp, innerOff, innerLen ->
                            if (innerOp == 5) {
                              decodeChatMessageSliceOrNull(inflatedBuf, innerOff, innerLen, roomId)?.let(batch::add)
                            }
                          }
                          batch
                        }
                        if (decodedBatch != null) {
                          for (i in 0 until decodedBatch.size) {
                            trySend(decodedBatch[i])
                          }
                        }
                      }
                      3 -> {
                        if (warnedBrotli.compareAndSet(false, true)) {
                          AppLog.w("CatTV-Bilibili", "received Brotli (ver=3) danmaku frame despite protover=2 roomId=$roomId")
                        }
                      }
                      else -> {
                        decodeChatMessageSliceOrNull(raw, bodyOff, bodyLen, roomId)?.let(::trySend)
                      }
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
          socketRef.getAndSet(socket)?.let { runCatching { it.cancel() } }

          try {
            sessionClosed.await()
          } catch (ce: CancellationException) {
            throw ce
          } finally {
            attemptClosed.set(true)
            sessionClosed.complete(null)
            heartbeatRef.getAndSet(null)?.cancel()
            if (socketRef.compareAndSet(socket, null)) {
              runCatching { socket.cancel() }
            }
          }

          val openedAt = openedAtMs.get()
          if (openedAt > 0L && SystemClock.elapsedRealtime() - openedAt >= 15_000L) {
            sustainedSession = true
          }
          if (authOk.get()) {
            break
          }
        }

        backoffMs = if (sustainedSession) 1_200L else (backoffMs * 2).coerceAtMost(30_000L)
        if (!isActive) break
        val jittered = (backoffMs * Random.nextDouble(0.8, 1.2)).toLong().coerceAtLeast(600L)
        delay(jittered)
      }
    }

    awaitClose {
      heartbeatRef.getAndSet(null)?.cancel()
      runCatching { socketRef.getAndSet(null)?.cancel() }
      job.cancel()
      zlibInflater.close()
    }
  }.buffer(capacity = 512, onBufferOverflow = BufferOverflow.DROP_OLDEST)
}
