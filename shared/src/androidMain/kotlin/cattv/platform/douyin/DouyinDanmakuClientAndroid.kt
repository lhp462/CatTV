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
 * - 优先复用已 prime 的 `roomId` + 缓存 `ttwid`，缺失或鉴权失败时回退抓页解析 `user_unique_id` / `room id_str`
 * - 单次计算 WebMsSDK `signature` 并跨 WS 节点复用
 * - OkHttp WebSocket 收包：解 PushFrame / gzip 或明文 / 锁外发 ack & chat message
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
    val cachedAtElapsedMs: Long = SystemClock.elapsedRealtime(),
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

    private const val VERSION_CODE = "180800"
    private const val WEBCAST_SDK_VERSION = "1.3.0"
    private const val UPDATE_VERSION_CODE = "1.3.0"

    private const val HEARTBEAT_MS: Long = 10_000L
    private const val RECEIVE_WATCHDOG_MS: Long = 65_000L
    private const val ROOM_INIT_CACHE_TTL_MS: Long = 10 * 60_000L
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
  private val roomInitCache = ConcurrentHashMap<String, RoomInit>()

  fun prime(webRid: String, roomId: String, msToken: String?) {
    val rid = webRid.trim()
    val rId = roomId.trim()
    if (rid.isBlank() || rId.isBlank()) return
    val now = SystemClock.elapsedRealtime()
    primed[rid] = PrimedEntry(PrimedContext(roomId = rId, msToken = msToken), updatedAtElapsedMs = now)
    roomInitCache[rid]?.let { cached ->
      if (cached.roomId != rId) {
        roomInitCache.remove(rid, cached)
      }
    }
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

  fun trimMemory() {
    webMsdkSigner.trimMemory()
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
      var forceHtmlScrapeNext = false

      while (isActive) {
        val primedCtx = primed[rid]?.ctx

        val init = suspendRunCatching {
          resolveRoomInit(webRid = rid, primedRoomId = primedCtx?.roomId, forceHtmlScrape = forceHtmlScrapeNext)
        }
          .onFailure { AppLog.e(TAG, "resolve room init failed webRid=$rid", it) }
          .getOrNull()

        if (init == null) {
          val jittered = (backoffMs * Random.nextDouble(0.8, 1.2)).toLong().coerceAtLeast(600L)
          delay(jittered)
          backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
          continue
        }

        // Compute WebMsSDK signature ONCE per reconnect cycle (independent of WS host base).
        val signature = suspendRunCatching {
          webMsdkSigner.signature(
            roomId = init.roomId,
            userUniqueId = init.userUniqueId,
            webcastSdkVersion = WEBCAST_SDK_VERSION,
            userAgent = USER_AGENT,
          )
        }.onFailure { err ->
          AppLog.e(TAG, "douyin WebMsSDK signature failed webRid=$rid roomId=${init.roomId}", err)
        }.getOrNull().orEmpty()

        if (signature.isBlank()) {
          val jittered = (backoffMs * Random.nextDouble(0.8, 1.2)).toLong().coerceAtLeast(1000L)
          delay(jittered)
          backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
          continue
        }

        val bases = WS_BASES.shuffled(RANDOM)
        var sustainedHealthy = false
        var anyConnected = false
        for (base in bases) {
          if (!isActive) break
          val done = CompletableDeferred<Unit>()
          val attemptClosed = AtomicBoolean(false)
          val connected = AtomicBoolean(false)
          val openedAtMs = AtomicLong(0L)
          val lastRecvAtMs = AtomicLong(0L)

          val wsUrl = buildWsUrl(base = base, init = init, signature = signature)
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
            private val pushFrameResult = DouyinProtoLite.PushFrameSliceResult()

            override fun onOpen(webSocket: WebSocket, response: Response) {
              if (!isActive || attemptClosed.get() || done.isCompleted) {
                runCatching { webSocket.cancel() }
                done.complete(Unit)
                return
              }
              connected.set(true)
              val now = SystemClock.elapsedRealtime()
              openedAtMs.set(now)
              lastRecvAtMs.set(now)
              AppLog.i(TAG, "douyin danmaku ws opened webRid=$rid roomId=${init.roomId} base=$base")
              val hbJob = this@callbackFlow.launch(Dispatchers.IO) {
                while (isActive && !attemptClosed.get() && !done.isCompleted) {
                  val idleMs = SystemClock.elapsedRealtime() - lastRecvAtMs.get()
                  if (idleMs > RECEIVE_WATCHDOG_MS) {
                    AppLog.w(TAG, "douyin danmaku receive watchdog idle=${idleMs}ms; reconnecting webRid=$rid")
                    runCatching { webSocket.cancel() }
                    done.complete(Unit)
                    break
                  }
                  val sent = runCatching { webSocket.send(hb) }.getOrDefault(false)
                  if (!sent) {
                    done.complete(Unit)
                    break
                  }
                  delay(HEARTBEAT_MS)
                }
              }
              heartbeatJobRef.getAndSet(hbJob)?.cancel()
              if (attemptClosed.get() || done.isCompleted) {
                heartbeatJobRef.getAndSet(null)?.cancel()
              }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
              if (done.isCompleted) return
              lastRecvAtMs.set(SystemClock.elapsedRealtime())
              val rawFrame = bytes.toByteArray()
              if (!DouyinProtoLite.decodePushFrameInPlace(rawFrame, pushFrameResult)) return

              val logId = pushFrameResult.logId
              val pOff = pushFrameResult.payloadOffset
              val pLen = pushFrameResult.payloadLength
              if (pLen <= 0 || pOff < 0 || pLen > rawFrame.size - pOff) return

              val isGzip = pLen >= 2 &&
                (rawFrame[pOff].toInt() and 0xFF) == 0x1F &&
                (rawFrame[pOff + 1].toInt() and 0xFF) == 0x8B

              var ackPacket: ByteArray? = null
              val chatBatch = ArrayList<DanmakuMessage>(4)

              if (isGzip) {
                gzipInflater.inflateGzip(
                  input = rawFrame,
                  offset = pOff,
                  length = pLen,
                ) { decompressedBuf, decompressedLen ->
                  if (decompressedLen <= 0) return@inflateGzip
                  DouyinProtoLite.processDecompressedResponse(
                    data = decompressedBuf,
                    length = decompressedLen,
                    roomId = rid,
                    onAckNeeded = { extOff, extLen ->
                      ackPacket = DouyinProtoLite.encodePushFrame(
                        payloadType = "ack",
                        logId = logId,
                        payload = decompressedBuf,
                        payloadOffset = extOff,
                        payloadLength = extLen,
                      )
                    },
                    onChat = { chatBatch.add(it) },
                  )
                }
              } else {
                // Support uncompressed PushFrame payloads directly without dropping ack or messages.
                val slice = if (pOff == 0) rawFrame else rawFrame.copyOfRange(pOff, pOff + pLen)
                DouyinProtoLite.processDecompressedResponse(
                  data = slice,
                  length = pLen,
                  roomId = rid,
                  onAckNeeded = { extOff, extLen ->
                    ackPacket = DouyinProtoLite.encodePushFrame(
                      payloadType = "ack",
                      logId = logId,
                      payload = slice,
                      payloadOffset = extOff,
                      payloadLength = extLen,
                    )
                  },
                  onChat = { chatBatch.add(it) },
                )
              }

              // Perform WebSocket send and channel emission outside ReusableZlibInflater.lock.
              ackPacket?.let { ack ->
                runCatching { webSocket.send(ack.toByteString()) }
              }
              for (i in 0 until chatBatch.size) {
                trySend(chatBatch[i])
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
                AppLog.e(
                  TAG,
                  "douyin danmaku ws failure webRid=$rid respCode=$respCode server=$server ct=$ct err=${t.message}",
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
            attemptClosed.set(true)
            done.complete(Unit)
            heartbeatJobRef.getAndSet(null)?.cancel()
            if (wsRef.compareAndSet(socket, null)) {
              runCatching { socket.cancel() }
            }
          }

          if (connected.get()) {
            anyConnected = true
            val openedAt = openedAtMs.get()
            if (openedAt > 0L && SystemClock.elapsedRealtime() - openedAt >= 15_000L) {
              sustainedHealthy = true
            }
            break
          }
        }

        // If fast primed/cached init failed to connect to any WS host, fall back to fresh HTML scrape once.
        forceHtmlScrapeNext = !anyConnected
        if (!anyConnected) {
          roomInitCache.remove(rid)
        }

        if (!isActive) break
        if (sustainedHealthy) {
          backoffMs = 1000L
        }
        val jittered = (backoffMs * Random.nextDouble(0.8, 1.2)).toLong().coerceAtLeast(600L)
        delay(jittered)
        backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
      }
    }

    awaitClose {
      heartbeatJobRef.getAndSet(null)?.cancel()
      runCatching { wsRef.getAndSet(null)?.cancel() }
      job.cancel()
      gzipInflater.close()
    }
  }.buffer(capacity = 512, onBufferOverflow = BufferOverflow.DROP_OLDEST)

  private suspend fun resolveRoomInit(
    webRid: String,
    primedRoomId: String?,
    forceHtmlScrape: Boolean,
  ): RoomInit {
    val now = SystemClock.elapsedRealtime()
    val primedValid = primedRoomId?.trim().orEmpty()
    if (!forceHtmlScrape) {
      roomInitCache[webRid]?.takeIf { cached ->
        now - cached.cachedAtElapsedMs < ROOM_INIT_CACHE_TTL_MS &&
          (primedValid.isEmpty() || cached.roomId == primedValid)
      }?.let { return it }
      // Fast path: when roomId was already primed from fetchRoomEnter, reuse cached ttwid + random uid
      // without downloading 300KB-1MB room HTML on every open/reconnect.
      if (primedValid.isNotBlank()) {
        val cookie = webApi.resolveTtwidCookie()
        val fast = RoomInit(
          roomId = primedValid,
          userUniqueId = randomDigits(12),
          cookieHeader = cookie,
          cachedAtElapsedMs = now,
        )
        cacheRoomInit(webRid, fast)
        return fast
      }
    }

    val initialCookie = webApi.resolveTtwidCookie(forceRefresh = forceHtmlScrape)
    val request = Request.Builder()
      .url("$REFERER_BASE/$webRid")
      .header("User-Agent", USER_AGENT)
      .header("Referer", REFERER_BASE)
      .header("Cookie", initialCookie)
      .build()

    http.newCall(request).awaitCancellable().use { resp ->
      if (!resp.isSuccessful) error("Douyin room page HTTP ${resp.code}")
      val setCookies = resp.headers("Set-Cookie")
      val cookieHeader = DouyinWebApiAndroid.extractTtwidPair(setCookies) ?: initialCookie

      val html = withContext(Dispatchers.IO) { resp.body?.string().orEmpty() }
      val rawUserUniqueId = extractUserUniqueId(html)
      val userUniqueId = rawUserUniqueId.ifBlank { randomDigits(12) }

      val fromHtml = extractRoomId(html)
      val roomId = if (forceHtmlScrape) {
        if (fromHtml.isNotBlank()) {
          fromHtml
        } else {
          suspendRunCatching { webApi.fetchRoomEnter(webRid).roomId?.trim().orEmpty() }
            .getOrDefault("")
            .ifBlank { primedValid }
        }
      } else if (primedValid.isNotBlank()) {
        primedValid
      } else if (fromHtml.isNotBlank()) {
        fromHtml
      } else {
        suspendRunCatching { webApi.fetchRoomEnter(webRid).roomId?.trim().orEmpty() }.getOrDefault("")
      }
      if (roomId.isBlank()) error("Cannot resolve roomId for webRid=$webRid")

      if (forceHtmlScrape && primedValid.isNotBlank() && roomId != primedValid) {
        primed[webRid]?.let { existing ->
          if (existing.ctx.roomId == primedValid) {
            primed.replace(
              webRid,
              existing,
              PrimedEntry(existing.ctx.copy(roomId = roomId), updatedAtElapsedMs = SystemClock.elapsedRealtime()),
            )
          }
        }
      }

      AppLog.i(
        TAG,
        "resolveRoomInit webRid=$webRid http=${resp.code} setCookie=${setCookies.size} " +
          "uidFromHtml=${rawUserUniqueId.isNotBlank()} primed=${primedValid.isNotBlank()} forceHtml=$forceHtmlScrape",
      )
      return RoomInit(roomId = roomId, userUniqueId = userUniqueId, cookieHeader = cookieHeader)
        .also { cacheRoomInit(webRid, it) }
    }
  }

  private fun cacheRoomInit(webRid: String, init: RoomInit) {
    if (roomInitCache.size >= MAX_PRIMED_ENTRIES && !roomInitCache.containsKey(webRid)) {
      roomInitCache.entries.minByOrNull { it.value.cachedAtElapsedMs }?.key?.let { roomInitCache.remove(it) }
    }
    roomInitCache[webRid] = init
  }

  private fun buildWsUrl(base: String, init: RoomInit, signature: String): String {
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

    return "$urlPrefix&signature=${encode(signature)}"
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
