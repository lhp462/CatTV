package cattv.platform.douyu

import android.os.SystemClock
import cattv.net.SharedOkHttp
import cattv.repo.DanmakuMessage
import cattv.util.AppLog
import cattv.util.suspendRunCatching
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min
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
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

class DouyuDanmakuClientAndroid(
  private val okHttp: OkHttpClient = SharedOkHttp.wsClient,
  private val realRoomIdResolver: (suspend (String) -> String?)? = null,
) {
  private companion object {
    val CHATMSG_TOKEN: ByteString = ByteString.of(*"type@=chatmsg/".toByteArray(Charsets.UTF_8))
    val DANMAKU_PORTS = intArrayOf(8506, 8505, 8504, 8503, 8502, 8501)
  }

  private fun decodeDouyuEscapes(value: String): String {
    if (!value.contains('@')) return value
    return value.replace("@S", "/").replace("@A", "@")
  }

  /** Single-pass STT parser avoiding 6 redundant scans & substring allocations per chat message. */
  private fun parseChatMessageOrNull(text: String, roomId: String): DanmakuMessage? {
    var isChatMsg = false
    var content: String? = null
    var user: String? = null
    var userLevel = 0
    var fans = 0
    var color: String? = null

    var pos = 0
    val len = text.length
    while (pos < len) {
      val slashIdx = text.indexOf('/', pos).let { if (it < 0) len else it }
      val eqIdx = text.indexOf("@=", pos)
      if (eqIdx in (pos + 1) until slashIdx) {
        val keyLen = eqIdx - pos
        val valStart = eqIdx + 2
        when {
          keyLen == 4 && text.regionMatches(pos, "type", 0, 4) -> {
            if (slashIdx - valStart == 7 && text.regionMatches(valStart, "chatmsg", 0, 7)) {
              isChatMsg = true
            } else {
              return null
            }
          }
          keyLen == 3 && text.regionMatches(pos, "txt", 0, 3) -> {
            content = decodeDouyuEscapes(text.substring(valStart, slashIdx))
          }
          keyLen == 2 && text.regionMatches(pos, "nn", 0, 2) -> {
            user = decodeDouyuEscapes(text.substring(valStart, slashIdx))
          }
          keyLen == 5 && text.regionMatches(pos, "level", 0, 5) -> {
            userLevel = text.substring(valStart, slashIdx).toIntOrNull() ?: 0
          }
          keyLen == 2 && text.regionMatches(pos, "bl", 0, 2) -> {
            fans = text.substring(valStart, slashIdx).toIntOrNull() ?: 0
          }
          keyLen == 3 && text.regionMatches(pos, "col", 0, 3) -> {
            color = decodeDouyuEscapes(text.substring(valStart, slashIdx))
          }
        }
      }
      pos = slashIdx + 1
    }

    if (!isChatMsg) return null
    val cleanContent = content.orEmpty()
    if (cleanContent.isBlank()) return null
    return DanmakuMessage(
      roomId = roomId,
      user = user.orEmpty().ifBlank { "unknown" },
      content = cleanContent,
      userLevel = userLevel,
      fansClubLevel = fans,
      color = color,
    )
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
      var resolvedRealRoomId: String? = null
      var backoff = 1000L
      var portCursor = 0
      while (isActive) {
        if (resolvedRealRoomId == null && realRoomIdResolver != null) {
          resolvedRealRoomId = suspendRunCatching { realRoomIdResolver.invoke(roomId) }
            .getOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        }
        val effectiveRoomId = resolvedRealRoomId ?: roomId
        val done = CompletableDeferred<Unit>()
        val attemptClosed = AtomicBoolean(false)
        val openedAtMs = AtomicLong(0L)
        val lastRecvAtMs = AtomicLong(0L)
        var attemptSocket: WebSocket? = null
        try {
          val port = DANMAKU_PORTS[portCursor % DANMAKU_PORTS.size]
          val req = Request.Builder()
            .url("wss://danmuproxy.douyu.com:$port/")
            .addHeader("Sec-WebSocket-Protocol", "binary")
            .build()

          val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
              if (!isActive || attemptClosed.get() || done.isCompleted) {
                runCatching { webSocket.cancel() }
                done.complete(Unit)
                return
              }
              val now = SystemClock.elapsedRealtime()
              openedAtMs.set(now)
              lastRecvAtMs.set(now)
              webSocket.send(encode("type@=loginreq/roomid@=$effectiveRoomId/"))
              webSocket.send(encode("type@=joingroup/rid@=$effectiveRoomId/gid@=-9999/"))

              if (!attemptClosed.get() && !done.isCompleted) {
                val hbJob = this@callbackFlow.launch(Dispatchers.IO) {
                  while (isActive && !attemptClosed.get() && !done.isCompleted) {
                    delay(45_000)
                    if (attemptClosed.get() || done.isCompleted) break
                    val idleMs = SystemClock.elapsedRealtime() - lastRecvAtMs.get()
                    if (idleMs > 110_000L) {
                      AppLog.w("CatTV-Douyu", "douyu danmaku receive watchdog idle=${idleMs}ms; reconnecting roomId=$effectiveRoomId")
                      runCatching { webSocket.cancel() }
                      done.complete(Unit)
                      break
                    }
                    val sent = runCatching { webSocket.send(heartbeatPacket) }.getOrDefault(false)
                    if (!sent) {
                      done.complete(Unit)
                      break
                    }
                  }
                }
                activeHeartbeatRef.getAndSet(hbJob)?.cancel()
                if (attemptClosed.get() || done.isCompleted) {
                  activeHeartbeatRef.getAndSet(null)?.cancel()
                }
              }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
              if (done.isCompleted) return
              lastRecvAtMs.set(SystemClock.elapsedRealtime())
              if (bytes.size < 18) return
              // Zero-allocation binary prefilter: ~90% of Douyu WS traffic is uenter/dgb/synexp, not chatmsg!
              if (bytes.indexOf(CHATMSG_TOKEN) < 0) return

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

                parseChatMessageOrNull(text, roomId)?.let { trySend(it) }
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
                AppLog.w("CatTV-Douyu", "douyu danmaku ws failure roomId=$effectiveRoomId port=$port code=${response?.code} err=${t.message}")
              }
              done.complete(Unit)
            }
          }

          val ws = okHttp.newWebSocket(req, listener)
          attemptSocket = ws
          activeSocketRef.getAndSet(ws)?.let { runCatching { it.cancel() } }
          done.await()
        } catch (ce: CancellationException) {
          throw ce
        } catch (t: Throwable) {
          AppLog.w("CatTV-Douyu", "douyu danmaku loop error roomId=$effectiveRoomId", t)
        } finally {
          attemptClosed.set(true)
          done.complete(Unit)
          activeHeartbeatRef.getAndSet(null)?.cancel()
          attemptSocket?.let { s ->
            activeSocketRef.compareAndSet(s, null)
            runCatching { s.cancel() }
          }
        }
        if (!isActive) break
        val openedAt = openedAtMs.get()
        // Require sustained session duration (>= 15s) before resetting backoff to prevent reconnect storms.
        val sustainedHealthy = openedAt > 0L && SystemClock.elapsedRealtime() - openedAt >= 15_000L
        if (sustainedHealthy) {
          backoff = 1000L
        } else {
          portCursor += 1
        }
        val jittered = (backoff * Random.nextDouble(0.8, 1.2)).toLong().coerceAtLeast(500L)
        delay(jittered)
        backoff = min(backoff * 2, 30_000L)
      }
    }

    awaitClose {
      activeHeartbeatRef.getAndSet(null)?.cancel()
      activeSocketRef.getAndSet(null)?.let { runCatching { it.cancel() } }
      job.cancel()
    }
  }.buffer(capacity = 512, onBufferOverflow = BufferOverflow.DROP_OLDEST)
}
