package cattv.platform.douyu

import android.os.SystemClock
import cattv.net.SharedOkHttp
import cattv.repo.DanmakuMessage
import cattv.util.AppLog
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

class DouyuDanmakuClientAndroid(
  private val okHttp: OkHttpClient = SharedOkHttp.wsClient,
) {
  private companion object {
    val CHATMSG_TOKEN: ByteString = ByteString.of(*"type@=chatmsg/".toByteArray(Charsets.UTF_8))
  }

  private fun decodeDouyuEscapes(value: String): String {
    if (!value.contains('@')) return value
    return value.replace("@S", "/").replace("@A", "@")
  }

  private fun extractSttField(content: String, key: String): String? {
    val token = "$key@="
    var searchFrom = 0
    while (searchFrom < content.length) {
      val idx = content.indexOf(token, searchFrom)
      if (idx < 0) return null
      if (idx == 0 || content[idx - 1] == '/') {
        val valStart = idx + token.length
        val valEnd = content.indexOf('/', valStart).let { if (it < 0) content.length else it }
        return decodeDouyuEscapes(content.substring(valStart, valEnd))
      }
      searchFrom = idx + token.length
    }
    return null
  }

  fun observe(roomId: String): Flow<DanmakuMessage> = callbackFlow {
    fun encode(msg: String): ByteString {
      val msgBytes = msg.toByteArray(Charsets.UTF_8)
      val packetLen = msgBytes.size + 9
      val buf = ByteBuffer.allocate(4 + 4 + 2 + 1 + 1 + msgBytes.size + 1)
      buf.order(ByteOrder.LITTLE_ENDIAN)
      buf.putInt(packetLen)
      buf.putInt(packetLen)
      buf.putShort(689.toShort())
      buf.put(0)
      buf.put(0)
      buf.put(msgBytes)
      buf.put(0)
      return ByteString.of(*buf.array())
    }

    val heartbeatPacket = encode("type@=mrkl/")
    val activeSocketRef = AtomicReference<WebSocket?>(null)
    val activeHeartbeatRef = AtomicReference<Job?>(null)

    val job = launch(Dispatchers.IO) {
      var backoff = 1000L
      while (isActive) {
        val done = CompletableDeferred<Unit>()
        val openedAtMs = AtomicLong(0L)
        val sessionHealthy = AtomicBoolean(false)
        try {
          val req = Request.Builder()
            .url("wss://danmuproxy.douyu.com:8506/")
            .addHeader("Sec-WebSocket-Protocol", "binary")
            .build()

          val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
              if (!isActive || done.isCompleted) {
                runCatching { webSocket.close(1000, "cancelled") }
                done.complete(Unit)
                return
              }
              activeSocketRef.set(webSocket)
              openedAtMs.set(SystemClock.elapsedRealtime())
              webSocket.send(encode("type@=loginreq/roomid@=$roomId/"))
              webSocket.send(encode("type@=joingroup/rid@=$roomId/gid@=-9999/"))

              if (!done.isCompleted) {
                val hbJob = this@callbackFlow.launch(Dispatchers.IO) {
                  while (isActive && !done.isCompleted) {
                    delay(45_000)
                    if (done.isCompleted) break
                    val sent = runCatching { webSocket.send(heartbeatPacket) }.getOrDefault(false)
                    if (!sent) {
                      done.complete(Unit)
                      break
                    }
                  }
                }
                activeHeartbeatRef.getAndSet(hbJob)?.cancel()
                if (done.isCompleted) {
                  activeHeartbeatRef.getAndSet(null)?.cancel()
                }
              }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
              if (done.isCompleted) return
              sessionHealthy.set(true)
              if (bytes.size < 18) return
              // Zero-allocation binary prefilter: ~90% of Douyu WS traffic is uenter/dgb/synexp, not chatmsg!
              if (bytes.indexOf(CHATMSG_TOKEN) < 0) return

              // Douyu frequently bundles multiple length-prefixed STT packets inside a single WS binary frame.
              val raw = bytes.toByteArray()
              var offset = 0
              while (offset <= raw.size - 12) {
                val pktLen = (raw[offset].toInt() and 0xFF) or
                  ((raw[offset + 1].toInt() and 0xFF) shl 8) or
                  ((raw[offset + 2].toInt() and 0xFF) shl 16) or
                  ((raw[offset + 3].toInt() and 0xFF) shl 24)
                if (pktLen < 9 || pktLen > raw.size - offset - 4) break
                val frameEnd = offset + 4 + pktLen

                val bodyStart = offset + 12
                val bodyEnd = if (frameEnd > bodyStart && raw[frameEnd - 1].toInt() == 0) frameEnd - 1 else frameEnd
                offset = frameEnd
                if (bodyEnd <= bodyStart) continue

                val text = runCatching {
                  String(raw, bodyStart, bodyEnd - bodyStart, Charsets.UTF_8)
                }.getOrNull() ?: continue

                if (extractSttField(text, "type") != "chatmsg") continue
                val content = extractSttField(text, "txt").orEmpty()
                if (content.isBlank()) continue
                val user = extractSttField(text, "nn").orEmpty().ifBlank { "unknown" }
                val userLevel = extractSttField(text, "level")?.toIntOrNull() ?: 0
                val fans = extractSttField(text, "bl")?.toIntOrNull() ?: 0
                val color = extractSttField(text, "col")

                trySend(
                  DanmakuMessage(
                    roomId = roomId,
                    user = user,
                    content = content,
                    userLevel = userLevel,
                    fansClubLevel = fans,
                    color = color,
                  ),
                )
              }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
              runCatching { webSocket.close(code, reason) }
              done.complete(Unit)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
              done.complete(Unit)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
              if (isActive && !done.isCompleted) {
                AppLog.w("CatTV-Douyu", "douyu danmaku ws failure roomId=$roomId code=${response?.code} err=${t.message}")
              }
              done.complete(Unit)
            }
          }

          val ws = okHttp.newWebSocket(req, listener)
          activeSocketRef.getAndSet(ws)?.let { runCatching { it.cancel() } }
          done.await()
        } catch (ce: CancellationException) {
          throw ce
        } catch (t: Throwable) {
          AppLog.w("CatTV-Douyu", "douyu danmaku loop error roomId=$roomId", t)
        } finally {
          done.complete(Unit)
          activeHeartbeatRef.getAndSet(null)?.cancel()
          activeSocketRef.getAndSet(null)?.let { runCatching { it.cancel() } }
        }
        if (!isActive) break
        val openedAt = openedAtMs.get()
        val healthy = sessionHealthy.get() || (openedAt > 0L && SystemClock.elapsedRealtime() - openedAt >= 15_000L)
        if (healthy) {
          backoff = 1000L
        }
        delay(backoff)
        backoff = min(backoff * 2, 30_000L)
      }
    }

    awaitClose {
      activeHeartbeatRef.getAndSet(null)?.cancel()
      activeSocketRef.getAndSet(null)?.let { runCatching { it.cancel() } }
      job.cancel()
    }
  }
}
