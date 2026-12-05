package cattv.platform.huya

import android.os.SystemClock
import cattv.net.SharedOkHttp
import cattv.repo.DanmakuMessage
import cattv.util.AppLog
import cattv.util.suspendRunCatching
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString

class HuyaDanmakuClientAndroid(
  // Use system-proxy baseClient (aligned with stream & WebSocket clients) so proxied networks work consistently.
  private val http: OkHttpClient = SharedOkHttp.baseClient,
  private val wsClient: OkHttpClient = SharedOkHttp.wsClient,
) {
  companion object {
    // Copied from CatTV-heroui desktop backend (src-tauri/src/platforms/huya/danmaku.rs).
    // Do not modify unless upstream changes.
    private val HEARTBEAT: ByteArray = byteArrayOf(
      0x00, 0x03, 0x1d, 0x00, 0x00, 0x69, 0x00, 0x00, 0x00, 0x69, 0x10, 0x03, 0x2c, 0x3c, 0x4c, 0x56,
      0x08, 0x6f, 0x6e, 0x6c, 0x69, 0x6e, 0x65, 0x75, 0x69, 0x66, 0x0f, 0x4f, 0x6e, 0x55, 0x73, 0x65,
      0x72, 0x48, 0x65, 0x61, 0x72, 0x74, 0x42, 0x65, 0x61, 0x74, 0x7d, 0x00, 0x00, 0x3c, 0x08, 0x00,
      0x01, 0x06, 0x04, 0x74, 0x52, 0x65, 0x71, 0x1d, 0x00, 0x00, 0x2f, 0x0a, 0x0a, 0x0c, 0x16, 0x00,
      0x26, 0x00, 0x36, 0x07, 0x61, 0x64, 0x72, 0x5f, 0x77, 0x61, 0x70, 0x46, 0x00, 0x0b, 0x12, 0x03,
      0xae.toByte(), 0xf0.toByte(), 0x0f, 0x22, 0x03, 0xae.toByte(), 0xf0.toByte(), 0x0f, 0x3c, 0x42,
      0x6d, 0x52, 0x02, 0x60, 0x5c, 0x60, 0x01, 0x7c, 0x82.toByte(), 0x00, 0x0b, 0xb0.toByte(), 0x1f,
      0x9c.toByte(), 0xac.toByte(), 0x0b, 0x8c.toByte(), 0x98.toByte(), 0x0c, 0xa8.toByte(), 0x0c,
    )
    private val HEARTBEAT_BYTES: ByteString = HEARTBEAT.toByteString()

    private const val HEARTBEAT_INTERVAL_MS = 20_000L
    private const val RESUBSCRIBE_IDLE_MS = 35_000L
    private const val WATCHDOG_IDLE_MS = 55_000L
    private const val STATS_INTERVAL_MS = 60_000L

    private const val UA =
      "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
  }

  fun observe(roomId: String): Flow<DanmakuMessage> = callbackFlow {
    val wsRef = AtomicReference<WebSocket?>(null)
    val heartbeatJobRef = AtomicReference<Job?>(null)
    val watchdogJobRef = AtomicReference<Job?>(null)
    val statsJobRef = AtomicReference<Job?>(null)
    val recvCount = AtomicLong(0)
    val decodedCount = AtomicLong(0)
    val decodeErrCount = AtomicLong(0)
    val droppedCount = AtomicLong(0)
    val lastBinaryAtMs = AtomicLong(0)
    val resubscribeSent = AtomicBoolean(false)
    val resubscribeAtMs = AtomicLong(0)

    val job = launch(Dispatchers.IO) {
      var backoffMs = 1000L
      while (isActive) {
        val wsInfo = suspendRunCatching { HuyaHerouiAlgo.fetchWsInfo(http, roomId) }
          .onFailure { AppLog.e("CatTV-Huya", "fetch huya ws info failed roomId=$roomId", it) }
          .getOrNull()

        if (wsInfo == null) {
          delay(backoffMs)
          backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
          continue
        }

        AppLog.i("CatTV-Huya", "huya danmaku connecting roomId=$roomId ayyuid=${wsInfo.ayyuid} regLen=${wsInfo.registerPayload.size}")

        val registerBytes = wsInfo.registerPayload.toByteString()
        val done = CompletableDeferred<Unit>()
        val openedAtMs = AtomicLong(0L)
        val sessionRecvCount = AtomicLong(0L)
        val peeked = AtomicInteger(0)

        val request = Request.Builder()
          .url(wsInfo.wsUrl)
          .header("Origin", "https://www.huya.com")
          .header("Referer", "https://www.huya.com/")
          .header("User-Agent", UA)
          .build()

        val ws = wsClient.newWebSocket(
          request,
          object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
              if (!isActive || done.isCompleted) {
                runCatching { webSocket.cancel() }
                done.complete(Unit)
                return
              }
              AppLog.i("CatTV-Huya", "huya danmaku ws opened roomId=$roomId")
              val now = SystemClock.elapsedRealtime()
              openedAtMs.set(now)
              lastBinaryAtMs.set(now)
              resubscribeSent.set(false)
              resubscribeAtMs.set(0L)

              if (!webSocket.send(registerBytes)) {
                done.complete(Unit)
                return
              }

              heartbeatJobRef.getAndSet(
                this@callbackFlow.launch(Dispatchers.IO) {
                  var hb = 0
                  while (isActive && !done.isCompleted) {
                    hb += 1
                    val ok = runCatching { webSocket.send(HEARTBEAT_BYTES) }.getOrDefault(false)
                    if (!ok) {
                      AppLog.w("CatTV-Huya", "huya heartbeat send failed roomId=$roomId hb=$hb")
                      done.complete(Unit)
                      break
                    }
                    if (hb <= 3 || hb % 6 == 0) {
                      AppLog.i("CatTV-Huya", "huya heartbeat sent roomId=$roomId hb=$hb")
                    }
                    delay(HEARTBEAT_INTERVAL_MS)
                  }
                },
              )?.cancel()

              watchdogJobRef.getAndSet(
                this@callbackFlow.launch(Dispatchers.IO) {
                  while (isActive && !done.isCompleted) {
                    delay(5_000L)
                    val last = lastBinaryAtMs.get()
                    if (last <= 0L) continue
                    val currentNow = SystemClock.elapsedRealtime()
                    val idleMs = currentNow - last
                    val sinceResub = resubscribeAtMs.get().let { if (it <= 0L) Long.MAX_VALUE else (currentNow - it) }

                    if (idleMs >= RESUBSCRIBE_IDLE_MS && !resubscribeSent.get() && sessionRecvCount.get() > 0) {
                      resubscribeSent.set(true)
                      resubscribeAtMs.set(currentNow)
                      AppLog.w(
                        "CatTV-Huya",
                        "huya danmaku idle, re-send subscribe roomId=$roomId idleMs=$idleMs recv=${recvCount.get()} decoded=${decodedCount.get()}",
                      )
                      runCatching { webSocket.send(registerBytes) }
                      runCatching { webSocket.send(HEARTBEAT_BYTES) }
                      continue
                    }

                    if (idleMs >= WATCHDOG_IDLE_MS && sinceResub >= 10_000L) {
                      AppLog.w(
                        "CatTV-Huya",
                        "huya danmaku idle too long, force reconnect roomId=$roomId idleMs=$idleMs recv=${recvCount.get()} decoded=${decodedCount.get()} decodeErr=${decodeErrCount.get()} dropped=${droppedCount.get()}",
                      )
                      runCatching { webSocket.cancel() }
                      done.complete(Unit)
                      break
                    }
                  }
                },
              )?.cancel()

              statsJobRef.getAndSet(
                this@callbackFlow.launch(Dispatchers.IO) {
                  while (isActive && !done.isCompleted) {
                    delay(STATS_INTERVAL_MS)
                    val last = lastBinaryAtMs.get()
                    val idleMs = if (last <= 0L) -1L else (SystemClock.elapsedRealtime() - last)
                    AppLog.i(
                      "CatTV-Huya",
                      "huya danmaku stats roomId=$roomId recv=${recvCount.get()} decoded=${decodedCount.get()} decodeErr=${decodeErrCount.get()} dropped=${droppedCount.get()} idleMs=$idleMs",
                    )
                  }
                },
              )?.cancel()
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
              if (done.isCompleted) return
              lastBinaryAtMs.set(SystemClock.elapsedRealtime())
              resubscribeSent.set(false)
              resubscribeAtMs.set(0L)

              val recv = recvCount.incrementAndGet()
              sessionRecvCount.incrementAndGet()
              val data = bytes.toByteArray()
              if (AppLog.isDebugBuild() && (peeked.get() < 8 || recv % 200L == 0L)) {
                peeked.incrementAndGet()
                runCatching { HuyaHerouiAlgo.peekCmds(data) }
                  .onSuccess { (top, nested) ->
                    AppLog.d("CatTV-Huya", "huya ws msg len=${data.size} top=$top nested=$nested roomId=$roomId")
                  }
                  .onFailure { e ->
                    AppLog.w("CatTV-Huya", "huya ws msg peek failed len=${data.size} roomId=$roomId err=${e::class.java.simpleName}:${e.message}")
                  }
              }

              val chats = runCatching { HuyaHerouiAlgo.decodeChats(data) }
                .onFailure {
                  val err = decodeErrCount.incrementAndGet()
                  if (err <= 5 || err % 50L == 0L) {
                    AppLog.w("CatTV-Huya", "huya danmaku decode error roomId=$roomId recv=$recv errCount=$err len=${data.size}", it)
                  }
                }
                .getOrDefault(emptyList())
              if (chats.isEmpty()) return

              for (chat in chats) {
                decodedCount.incrementAndGet()
                val r = trySend(DanmakuMessage(roomId = roomId, user = chat.user, content = chat.content))
                if (r.isFailure) {
                  val dropped = droppedCount.incrementAndGet()
                  if (dropped <= 5 || dropped % 100L == 0L) {
                    AppLog.w("CatTV-Huya", "huya danmaku dropped (channel backpressure) roomId=$roomId dropped=$dropped")
                  }
                }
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
                AppLog.w("CatTV-Huya", "huya danmaku ws failure roomId=$roomId code=${response?.code} err=${t.message}")
              }
              done.complete(Unit)
            }
          },
        )
        wsRef.getAndSet(ws)?.let { runCatching { it.cancel() } }

        try {
          done.await()
        } catch (ce: CancellationException) {
          throw ce
        } finally {
          statsJobRef.getAndSet(null)?.cancel()
          watchdogJobRef.getAndSet(null)?.cancel()
          heartbeatJobRef.getAndSet(null)?.cancel()
          if (wsRef.compareAndSet(ws, null)) {
            runCatching { ws.cancel() }
          }
        }

        if (!isActive) break
        val openedAt = openedAtMs.get()
        // Require sustained session duration (>= 15s) before resetting backoff to prevent reconnect storms.
        val sustainedHealthy = openedAt > 0L && SystemClock.elapsedRealtime() - openedAt >= 15_000L
        if (sustainedHealthy) {
          backoffMs = 1000L
        }
        val jittered = (backoffMs * Random.nextDouble(0.8, 1.2)).toLong().coerceAtLeast(500L)
        AppLog.i(
          "CatTV-Huya",
          "huya danmaku reconnecting roomId=$roomId backoffMs=$jittered recv=${recvCount.get()} decoded=${decodedCount.get()} decodeErr=${decodeErrCount.get()} dropped=${droppedCount.get()}",
        )
        delay(jittered)
        backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
      }
    }

    awaitClose {
      statsJobRef.getAndSet(null)?.cancel()
      watchdogJobRef.getAndSet(null)?.cancel()
      heartbeatJobRef.getAndSet(null)?.cancel()
      wsRef.getAndSet(null)?.let { runCatching { it.cancel() } }
      job.cancel()
      AppLog.i(
        "CatTV-Huya",
        "huya danmaku flow closed roomId=$roomId recv=${recvCount.get()} decoded=${decodedCount.get()} decodeErr=${decodeErrCount.get()} dropped=${droppedCount.get()}",
      )
    }
  }.buffer(capacity = 512, onBufferOverflow = BufferOverflow.DROP_OLDEST)
}
