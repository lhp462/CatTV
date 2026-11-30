package cattv.platform.douyin

import android.content.Context
import android.os.SystemClock
import cattv.net.SharedOkHttp
import cattv.net.awaitCancellable
import cattv.repo.DanmakuMessage
import cattv.util.AppLog
import cattv.util.ReusableZlibInflater
import cattv.util.suspendRunCatching
import java.io.Closeable
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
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
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString

/**
 * 抖音弹幕（Android, 纯 Kotlin/OkHttp）：
 * - GET `https://live.douyin.com/<webRid>` 解析 `user_unique_id` / `room id_str` / Cookie
 * - 拼接 WebSocket 参数 + WebMsSDK `signature`
 * - OkHttp WebSocket 收包：解 PushFrame / gzip / ack / chat message
 *
 * 参考 `kotlin-danmaku-android` 的实现结构重写；并移除对 Rust/JNI 的桥接依赖。
 */
class DouyinDanmakuClientAndroid(
  appContext: Context,
  private val webApi: DouyinWebApiAndroid,
  private val http: OkHttpClient = defaultHttpClient(),
  private val wsClient: OkHttpClient = defaultWsClient(),
) : Closeable {
  data class PrimedContext(
    val roomId: String,
    val msToken: String?,
  )

  private data class PrimedEntry(
    val ctx: PrimedContext,
    val updatedAtElapsedMs: Long,
  )

  private data class RoomInit(
    val roomId: String,
    val userUniqueId: String,
    val cookieHeader: String,
  )

  companion object {
    private const val TAG = "CatTV-Douyin"

    private const val USER_AGENT = DouyinWebApiAndroid.DEFAULT_USER_AGENT
    private const val REFERER_BASE = "https://live.douyin.com"

    private val WS_BASES = listOf(
      "wss://webcast5-ws-web-hl.douyin.com/webcast/im/push/v2/?",
      "wss://webcast3-ws-web-lq.douyin.com/webcast/im/push/v2/?",
      "wss://webcast5-ws-web-lf.douyin.com/webcast/im/push/v2/?",
    )

    // 与 kotlin-danmaku-android 保持一致的参数组合（移动端已验证可用）。
    private const val VERSION_CODE = "180800"
    private const val WEBCAST_SDK_VERSION = "1.3.0"
    private const val UPDATE_VERSION_CODE = "1.3.0"

    private const val HEARTBEAT_MS: Long = 10_000
    private const val MAX_PRIMED_ENTRIES = 64
    private val RANDOM = SecureRandom()

    private val USER_UNIQUE_ID_PATTERNS = listOf(
      Regex("""\\\"user_unique_id\\\":\\\"(\d+)\\\""""),
      Regex(""""user_unique_id"\s*:\s*"(\d+)""""),
    )

    private val ROOM_ID_PATTERNS = listOf(
      Regex("""\\\"roomInfo\\\":\{\\\"room\\\":\{\\\"id_str\\\":\\\"(\d+)\\\""""),
      Regex(""""id_str"\s*:\s*"(\d+)""""),
    )

    private fun defaultHttpClient(): OkHttpClient =
      SharedOkHttp.baseClient.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .build()

    private fun defaultWsClient(): OkHttpClient = SharedOkHttp.wsClient
  }

  private val webMsdkSigner = DouyinWebMsdkSignatureAndroid(appContext)
  private val primed = ConcurrentHashMap<String, PrimedEntry>()

  fun prime(webRid: String, roomId: String, msToken: String?) {
    val rid = webRid.trim()
    val rId = roomId.trim()
    if (rid.isBlank() || rId.isBlank()) return
    val now = SystemClock.elapsedRealtime()
    primed[rid] = PrimedEntry(PrimedContext(roomId = rId, msToken = msToken), updatedAtElapsedMs = now)
    if (primed.size > MAX_PRIMED_ENTRIES) {
      val targetSize = (MAX_PRIMED_ENTRIES * 3) / 4
      val toRemove = (primed.size - targetSize).coerceAtLeast(1)
      primed.entries
        .sortedBy { it.value.updatedAtElapsedMs }
        .take(toRemove)
        .forEach { primed.remove(it.key, it.value) }
    }
    AppLog.i(TAG, "prime douyin danmaku webRid=$rid roomId=$rId msToken=${!msToken.isNullOrBlank()}")
  }

  override fun close() {
    webMsdkSigner.close()
  }

  fun observe(webRid: String): Flow<DanmakuMessage> = callbackFlow {
    val rid = webRid.trim()
    if (rid.isBlank()) {
      close(IllegalArgumentException("webRid is blank"))
      return@callbackFlow
    }

    val wsRef = AtomicReference<WebSocket?>(null)
    val heartbeatJobRef = AtomicReference<Job?>(null)
    val gzipInflater = ReusableZlibInflater(nowrap = true, initialCapacity = 32 * 1024)

    val job = launch(Dispatchers.IO) {
      val hb = DouyinProtoLite.encodePushFrame(payloadType = "hb", logId = 0L, payload = ByteArray(0)).toByteString()
      var backoffMs = 1000L

      while (isActive) {
        val primedCtx = primed[rid]?.ctx

        val init = suspendRunCatching { resolveRoomInit(webRid = rid, primedRoomId = primedCtx?.roomId) }
          .onFailure { AppLog.e(TAG, "resolve room init failed webRid=$rid", it) }
          .getOrNull()

        if (init == null) {
          delay(backoffMs)
          backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
          continue
        }

        val bases = WS_BASES.shuffled(RANDOM)
        var sessionHealthy = false
        for (base in bases) {
          if (!isActive) break
          val done = CompletableDeferred<Unit>()
          val connected = AtomicBoolean(false)
          val receivedAnyFrame = AtomicBoolean(false)
          val openedAtMs = AtomicLong(0L)

          val wsUrl = suspendRunCatching { buildWsUrl(base = base, init = init) }.getOrNull().orEmpty()
          if (wsUrl.isBlank()) continue

          AppLog.i(TAG, "douyin danmaku connecting webRid=$rid roomId=${init.roomId} uid=${init.userUniqueId.take(24)} base=$base")

          val req = Request.Builder()
            .url(wsUrl)
            .addHeader("accept", "application/json, text/plain, */*")
            .addHeader("accept-language", "zh-CN,zh;q=0.9,en;q=0.8")
            .addHeader("cache-control", "no-cache")
            .addHeader("pragma", "no-cache")
            .addHeader("User-Agent", USER_AGENT)
            .addHeader("Cookie", init.cookieHeader)
            .addHeader("Origin", REFERER_BASE)
            .addHeader("Referer", "$REFERER_BASE/$rid")
            .build()

          val listener = object : WebSocketListener() {
            // Dedicated per-WebSocket slice result eliminates cross-socket mutation during reconnect overlap.
            private val pushFrameResult = DouyinProtoLite.PushFrameSliceResult()

            override fun onOpen(webSocket: WebSocket, response: Response) {
              if (!isActive || done.isCompleted) {
                runCatching { webSocket.close(1000, "cancelled") }
                done.complete(Unit)
                return
              }
              connected.set(true)
              openedAtMs.set(SystemClock.elapsedRealtime())
              wsRef.set(webSocket)
              AppLog.i(TAG, "douyin danmaku ws opened webRid=$rid roomId=${init.roomId} base=$base")
              val hbJob = this@callbackFlow.launch(Dispatchers.IO) {
                while (isActive && !done.isCompleted) {
                  val sent = runCatching { webSocket.send(hb) }.getOrDefault(false)
                  if (!sent) {
                    done.complete(Unit)
                    break
                  }
                  delay(HEARTBEAT_MS)
                }
              }
              heartbeatJobRef.getAndSet(hbJob)?.cancel()
              if (done.isCompleted) {
                heartbeatJobRef.getAndSet(null)?.cancel()
              }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
              if (done.isCompleted) return
              receivedAnyFrame.set(true)
              val rawFrame = bytes.toByteArray()
              if (!DouyinProtoLite.decodePushFrameInPlace(rawFrame, pushFrameResult)) return

              val logId = pushFrameResult.logId
              gzipInflater.inflateGzip(
                input = rawFrame,
                offset = pushFrameResult.payloadOffset,
                length = pushFrameResult.payloadLength,
              ) { decompressedBuf, decompressedLen ->
                if (decompressedLen <= 0) return@inflateGzip
                DouyinProtoLite.processDecompressedResponse(
                  data = decompressedBuf,
                  length = decompressedLen,
                  roomId = rid,
                  onAckNeeded = { extOff, extLen ->
                    val ack = DouyinProtoLite.encodePushFrame(
                      payloadType = "ack",
                      logId = logId,
                      payload = decompressedBuf,
                      payloadOffset = extOff,
                      payloadLength = extLen,
                    )
                    webSocket.send(ack.toByteString())
                  },
                  onChat = { chatMsg ->
                    trySend(chatMsg)
                  },
                )
              }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
              AppLog.w(TAG, "douyin danmaku ws closing code=$code reason=$reason webRid=$rid")
              runCatching { webSocket.close(code, reason) }
              done.complete(Unit)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
              AppLog.w(TAG, "douyin danmaku ws closed code=$code reason=$reason webRid=$rid")
              done.complete(Unit)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
              if (isActive && !done.isCompleted) {
                val respCode = response?.code
                val server = response?.header("server").orEmpty()
                val ct = response?.header("content-type").orEmpty()
                val location = response?.header("location").orEmpty()
                val peek = runCatching {
                  response?.peekBody(2048)?.string()
                    ?.replace('\n', ' ')
                    ?.replace('\r', ' ')
                    ?.take(260)
                    .orEmpty()
                }.getOrDefault("")
                AppLog.e(
                  TAG,
                  "douyin danmaku ws failure webRid=$rid respCode=$respCode server=$server ct=$ct location=$location peek=$peek",
                  t,
                )
              }
              done.complete(Unit)
            }
          }

          val socket = wsClient.newWebSocket(req, listener)
          wsRef.getAndSet(socket)?.let { runCatching { it.cancel() } }

          try {
            done.await()
          } catch (ce: CancellationException) {
            throw ce
          } finally {
            done.complete(Unit)
            heartbeatJobRef.getAndSet(null)?.cancel()
            if (wsRef.compareAndSet(socket, null)) {
              runCatching { socket.cancel() }
            }
          }

          if (connected.get()) {
            val openedAt = openedAtMs.get()
            if (receivedAnyFrame.get() || (openedAt > 0L && SystemClock.elapsedRealtime() - openedAt >= 15_000L)) {
              sessionHealthy = true
            }
            break
          }
        }

        if (!isActive) break
        if (sessionHealthy) {
          backoffMs = 1000L
        }
        delay(backoffMs)
        backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
      }
    }

    awaitClose {
      heartbeatJobRef.getAndSet(null)?.cancel()
      runCatching { wsRef.getAndSet(null)?.cancel() }
      job.cancel()
      gzipInflater.close()
    }
  }

  private suspend fun resolveRoomInit(webRid: String, primedRoomId: String?): RoomInit {
    val initialCookie = webApi.resolveTtwidCookie()
    val request = Request.Builder()
      .url("$REFERER_BASE/$webRid")
      .header("User-Agent", USER_AGENT)
      .header("Referer", REFERER_BASE)
      .header("Cookie", initialCookie)
      .build()

    http.newCall(request).awaitCancellable().use { resp ->
      val setCookies = resp.headers("Set-Cookie")
      val cookieHeader = DouyinWebApiAndroid.extractTtwidPair(setCookies) ?: initialCookie

      val html = withContext(Dispatchers.IO) { resp.body?.string().orEmpty() }
      val rawUserUniqueId = extractUserUniqueId(html)
      val userUniqueId = rawUserUniqueId.ifBlank { randomDigits(12) }

      val primedValid = primedRoomId?.trim().orEmpty()
      val roomId = if (primedValid.isNotBlank()) {
        primedValid
      } else {
        val fromHtml = extractRoomId(html)
        if (fromHtml.isNotBlank()) {
          fromHtml
        } else {
          suspendRunCatching { webApi.fetchRoomEnter(webRid).roomId?.trim().orEmpty() }.getOrDefault("")
        }
      }
      if (roomId.isBlank()) error("Cannot resolve roomId for webRid=$webRid")

      AppLog.i(
        TAG,
        "resolveRoomInit webRid=$webRid http=${resp.code} setCookie=${setCookies.size} " +
          "uidFromHtml=${rawUserUniqueId.isNotBlank()} primed=${primedValid.isNotBlank()}",
      )
      return RoomInit(roomId = roomId, userUniqueId = userUniqueId, cookieHeader = cookieHeader)
    }
  }

  private suspend fun buildWsUrl(base: String, init: RoomInit): String {
    val ts = System.currentTimeMillis()
    val urlPrefix =
      base +
        listOf(
          "app_name=douyin_web",
          "version_code=$VERSION_CODE",
          "webcast_sdk_version=$WEBCAST_SDK_VERSION",
          "update_version_code=$UPDATE_VERSION_CODE",
          "compress=gzip",
          "cursor=${encode("h-1_t-${ts}_r-1_d-1_u-1")}",
          "host=${encode("https://live.douyin.com")}",
          "aid=6383",
          "live_id=1",
          "did_rule=3",
          "debug=false",
          "maxCacheMessageNumber=20",
          "endpoint=live_pc",
          "support_wrds=1",
          "im_path=${encode("/webcast/im/fetch/")}",
          "user_unique_id=${init.userUniqueId}",
          "device_platform=web",
          "cookie_enabled=true",
          "screen_width=1920",
          "screen_height=1080",
          "browser_language=zh-CN",
          "browser_platform=Win32",
          "browser_name=Mozilla",
          "browser_version=${encode(USER_AGENT.removePrefix("Mozilla/"))}",
          "browser_online=true",
          "tz_name=Asia/Shanghai",
          "identity=audience",
          "room_id=${init.roomId}",
          "heartbeatDuration=0",
        ).joinToString("&")

    val sig = suspendRunCatching {
      webMsdkSigner.signature(
        roomId = init.roomId,
        userUniqueId = init.userUniqueId,
        webcastSdkVersion = WEBCAST_SDK_VERSION,
        userAgent = USER_AGENT,
      )
    }.getOrNull().orEmpty()

    if (sig.isBlank()) return ""
    return "$urlPrefix&signature=${encode(sig)}"
  }

  private fun extractUserUniqueId(html: String): String {
    for (re in USER_UNIQUE_ID_PATTERNS) {
      val m = re.find(html) ?: continue
      val id = m.groupValues.getOrNull(1).orEmpty()
      if (id.isNotBlank()) return id.trim()
    }
    return ""
  }

  private fun extractRoomId(html: String): String {
    for (re in ROOM_ID_PATTERNS) {
      val m = re.find(html) ?: continue
      val id = m.groupValues.getOrNull(1).orEmpty()
      if (id.isNotBlank()) return id.trim()
    }
    return ""
  }

  private fun randomDigits(n: Int): String {
    val sb = StringBuilder(n)
    repeat(n) { sb.append(('0'.code + RANDOM.nextInt(10)).toChar()) }
    return sb.toString()
  }

  private fun encode(s: String): String = URLEncoder.encode(s, "UTF-8")
}
