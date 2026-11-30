package cattv.platform.douyu

import cattv.net.SharedOkHttp
import cattv.repo.DanmakuMessage
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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

    launch {
      var backoff = 1000L
      while (isActive) {
        val done = CompletableDeferred<Unit>()
        var socket: WebSocket? = null
        var heartbeatJob: kotlinx.coroutines.Job? = null
        try {
          val req = Request.Builder()
            .url("wss://danmuproxy.douyu.com:8506/")
            .addHeader("Sec-WebSocket-Protocol", "binary")
            .build()

          val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
              socket = webSocket
              webSocket.send(encode("type@=loginreq/roomid@=$roomId/"))
              webSocket.send(encode("type@=joingroup/rid@=$roomId/gid@=-9999/"))

              heartbeatJob = launch {
                while (isActive) {
                  delay(45_000)
                  socket?.send(heartbeatPacket) ?: break
                }
              }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
              if (bytes.size < 18) return
              // Zero-allocation binary prefilter: ~90% of Douyu WS traffic is uenter/dgb/synexp, not chatmsg!
              if (bytes.indexOf(CHATMSG_TOKEN) < 0) return

              // Douyu frequently bundles multiple length-prefixed STT packets inside a single WS binary frame.
              val raw = bytes.toByteArray()
              var offset = 0
              while (offset + 12 <= raw.size) {
                val pktLen = (raw[offset].toInt() and 0xFF) or
                  ((raw[offset + 1].toInt() and 0xFF) shl 8) or
                  ((raw[offset + 2].toInt() and 0xFF) shl 16) or
                  ((raw[offset + 3].toInt() and 0xFF) shl 24)
                val frameEnd = offset + 4 + pktLen
                if (pktLen < 9 || frameEnd > raw.size) break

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
              webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
              done.complete(Unit)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
              done.complete(Unit)
            }
          }

          socket = okHttp.newWebSocket(req, listener)
          done.await()
        } catch (ce: CancellationException) {
          throw ce
        } catch (_: Throwable) {
          // ignore
        } finally {
          heartbeatJob?.cancel()
          socket?.cancel()
        }
        delay(backoff)
        backoff = min(backoff * 2, 30_000L)
      }
    }

    awaitClose {
      // Child coroutines are cancelled automatically when the flow collector is cancelled.
    }
  }
}
