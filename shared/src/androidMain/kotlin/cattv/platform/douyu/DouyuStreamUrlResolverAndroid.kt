package cattv.platform.douyu

import android.content.Context
import android.os.SystemClock
import cattv.net.CdnHealthTracker
import cattv.repo.DouyuPlayInfo
import cattv.repo.DouyuPlayVariant
import cattv.ui.system.DeviceMediaCapabilities
import cattv.util.AppLog
import cattv.util.decodeHtmlEntities
import cattv.util.jsonElementToInt
import cattv.util.jsonElementToString
import cattv.util.sanitizeRoomIdSegment
import cattv.util.suspendRunCatching
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.headers
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

class DouyuStreamUrlResolverAndroid(
  private val appContext: Context,
  private val client: HttpClient,
  private val cookieProvider: () -> String? = { null },
  private val didProvider: () -> String? = { null },
) : Closeable {
  private val signer = DouyuJsSignerAndroid(appContext)
  private val json = Json {
    ignoreUnknownKeys = true
    isLenient = true
  }

  private data class CachedSession(
    val realRoomId: String,
    val homeH5EncScript: String,
    val signData: String,
    val playInfo: InternalPlayInfo,
    val didUsed: String,
    val loggedInAtCreation: Boolean,
    val useHevcAtCreation: Boolean,
    val signCreatedAtElapsedMs: Long,
    val scriptCreatedAtElapsedMs: Long,
  )

  private val sessionCache = ConcurrentHashMap<String, CachedSession>()
  private val sessionMutexes = Array(32) { Mutex() }

  private fun mutexForRoom(key: String): Mutex =
    sessionMutexes[(key.hashCode() and 0x7FFFFFFF) % sessionMutexes.size]

  private fun trimSessionCache(nowElapsedMs: Long) {
    if (sessionCache.size <= MAX_SESSION_CACHE_SIZE) return
    val cutoff = nowElapsedMs - SCRIPT_CACHE_TTL_MS
    sessionCache.entries.removeIf { it.value.scriptCreatedAtElapsedMs < cutoff }
    if (sessionCache.size <= MAX_SESSION_CACHE_SIZE) return
    val targetSize = (MAX_SESSION_CACHE_SIZE * 3) / 4
    val toRemove = (sessionCache.size - targetSize).coerceAtLeast(1)
    sessionCache.entries
      .sortedBy { it.value.scriptCreatedAtElapsedMs }
      .take(toRemove)
      .forEach { sessionCache.remove(it.key, it.value) }
  }

  fun clearSessionCache() {
    sessionCache.clear()
  }

  fun trimMemory() {
    signer.trimMemory()
  }

  fun peekRealRoomId(roomId: String): String? = sessionCache[roomId.trim()]?.realRoomId

  suspend fun resolveRealRoomId(roomId: String): String? = withContext(Dispatchers.IO) {
    peekRealRoomId(roomId)?.let { return@withContext it }
    val safeRoomId = sanitizeRoomIdSegment(roomId)
    if (safeRoomId.isEmpty()) return@withContext null
    suspendRunCatching { fetchRoomDetail(safeRoomId, currentDid()).first }.getOrNull()
  }

  override fun close() {
    signer.close()
  }

  private fun currentDid(): String {
    return didProvider()?.trim()?.takeIf { it.isNotBlank() } ?: DEFAULT_DOUYU_DID
  }

  private fun buildEffectiveCookieHeader(did: String): String? {
    val raw = cookieProvider()?.trim().orEmpty()
    if (raw.isEmpty()) return null
    return if (raw.contains("dy_did=", ignoreCase = true)) {
      raw
    } else {
      "$raw; dy_did=$did"
    }
  }

  private suspend fun getOrCreateSession(
    roomId: String,
    forceRefresh: Boolean = false,
    allowFastResign: Boolean = true,
    useHevc: Boolean = true,
  ): CachedSession {
    val key = roomId.trim()
    val did = currentDid()
    val hasCookie = !cookieProvider().isNullOrBlank()
    val now = SystemClock.elapsedRealtime()
    if (!forceRefresh) {
      sessionCache[key]?.takeIf {
        it.didUsed == did &&
          it.loggedInAtCreation == hasCookie &&
          it.useHevcAtCreation == useHevc &&
          now - it.signCreatedAtElapsedMs <= SESSION_CACHE_TTL_MS
      }?.let { return it }
    }
    val mutex = mutexForRoom(key)
    return mutex.withLock {
      val nowLocked = SystemClock.elapsedRealtime()
      val existing = sessionCache[key]
      if (
        !forceRefresh &&
        existing != null &&
        existing.didUsed == did &&
        existing.loggedInAtCreation == hasCookie &&
        existing.useHevcAtCreation == useHevc &&
        nowLocked - existing.signCreatedAtElapsedMs <= SESSION_CACHE_TTL_MS
      ) {
        return@withLock existing
      }

      // Fast 1-RTT re-sign path for seamless stream renewal: reuse cached room enc script (<1ms QuickJS sign)
      // so renewing a live stream only needs 1 POST (`getPlayUrl`) instead of 4 serial HTTP round-trips!
      if (
        allowFastResign &&
        existing != null &&
        existing.didUsed == did &&
        existing.loggedInAtCreation == hasCookie &&
        existing.useHevcAtCreation == useHevc &&
        nowLocked - existing.scriptCreatedAtElapsedMs <= SCRIPT_CACHE_TTL_MS
      ) {
        val freshSign = suspendRunCatching {
          signWithCachedScript(existing.realRoomId, existing.homeH5EncScript, did)
        }.getOrNull()
        if (!freshSign.isNullOrBlank()) {
          val updated = existing.copy(
            signData = freshSign,
            playInfo = existing.playInfo.copy(
              initialStreamUrl = null,
              initialUrlCreatedAtElapsedMs = 0L,
            ),
            signCreatedAtElapsedMs = SystemClock.elapsedRealtime(),
          )
          sessionCache[key] = updated
          return@withLock updated
        }
      }

      val (realRoomId, isLive) = fetchRoomDetail(key, did)
      if (!isLive) {
        sessionCache.remove(key)
        error("主播未开播")
      }
      val script = getHomeH5Enc(realRoomId, did)
      val signData = signWithCachedScript(realRoomId, script, did)
      val playInfo = getPlayQualities(realRoomId, signData, did, useHevc = useHevc)
      val createdTs = SystemClock.elapsedRealtime()
      val created = CachedSession(
        realRoomId = realRoomId,
        homeH5EncScript = script,
        signData = signData,
        playInfo = playInfo,
        didUsed = did,
        loggedInAtCreation = hasCookie,
        useHevcAtCreation = useHevc,
        signCreatedAtElapsedMs = createdTs,
        scriptCreatedAtElapsedMs = createdTs,
      )
      sessionCache[key] = created
      trimSessionCache(createdTs)
      created
    }
  }

  suspend fun resolve(
    roomId: String,
    quality: String? = null,
    cdn: String? = null,
    forceRefresh: Boolean = false,
    preferHevc: Boolean = true,
  ): String = withContext(Dispatchers.IO) {
    val safeRoomId = sanitizeRoomIdSegment(roomId)
    if (safeRoomId.isEmpty()) error("无效的斗鱼房间号")
    val useHevc = preferHevc && DeviceMediaCapabilities.supportsHardwareHevc

    suspend fun resolveWithCodec(hevc: Boolean, force: Boolean): String {
      val session = getOrCreateSession(
        roomId = safeRoomId,
        forceRefresh = force,
        allowFastResign = !force,
        useHevc = hevc,
      )
      val playInfo = session.playInfo
      val selectedRate = resolveRate(quality, playInfo.variants)
        // Douyu uses rate=0 for "原画" (best). Treat empty quality (auto) as "原画" first.
        ?: playInfo.variants.firstOrNull { it.rate == 0 }?.rate
        ?: playInfo.variants.maxOfOrNull { it.rate }
        ?: 0
      val selectedCdn = selectCdn(cdn, playInfo.cdns)

      // Fast path: reuse the fresh stream URL already returned by step-3 getPlayQualities (saves 1 POST RTT!)
      // when it matches the selected rate and CDN and is still very fresh (< 20s old).
      val initialUrl = playInfo.initialStreamUrl
      val initialCreatedAt = playInfo.initialUrlCreatedAtElapsedMs
      val initialFresh = initialCreatedAt > 0L &&
        SystemClock.elapsedRealtime() - initialCreatedAt <= 20_000L
      if (
        !force &&
        initialFresh &&
        initialUrl != null &&
        playInfo.initialRate == selectedRate &&
        playInfo.initialCdn.equals(selectedCdn, ignoreCase = true)
      ) {
        val consumed = sessionCache.replace(
          safeRoomId,
          session,
          session.copy(
            playInfo = playInfo.copy(
              initialStreamUrl = null,
              initialUrlCreatedAtElapsedMs = 0L,
            ),
          ),
        )
        if (consumed) {
          CdnHealthTracker.bindUrlToCdnTag(initialUrl, "douyu:$selectedCdn")
          return initialUrl
        }
      }

      return getPlayUrl(
        roomId = session.realRoomId,
        signData = session.signData,
        rate = selectedRate,
        cdn = selectedCdn,
        did = session.didUsed,
        useHevc = hevc,
      )
    }

    suspendRunCatching {
      resolveWithCodec(hevc = useHevc, force = forceRefresh)
    }.getOrElse { firstErr ->
      // If cached session/script failed, try one full refresh; if HEVC still fails (either during
      // getPlayQualities or getPlayUrl), cleanly fall back to H.264 (hevc=0).
      if (useHevc) {
        suspendRunCatching {
          if (!forceRefresh) resolveWithCodec(hevc = true, force = true) else throw firstErr
        }.getOrElse {
          AppLog.w("CatTV-Douyu", "hevc=1 failed for roomId=$safeRoomId (${firstErr.message}), falling back to hevc=0")
          resolveWithCodec(hevc = false, force = true)
        }
      } else if (!forceRefresh) {
        resolveWithCodec(hevc = false, force = true)
      } else {
        throw firstErr
      }
    }
  }

  suspend fun fetchPlayInfo(roomId: String): DouyuPlayInfo = withContext(Dispatchers.IO) {
    val safeRoomId = sanitizeRoomIdSegment(roomId)
    if (safeRoomId.isEmpty()) error("无效的斗鱼房间号")
    val useHevc = DeviceMediaCapabilities.supportsHardwareHevc
    val session = suspendRunCatching {
      getOrCreateSession(safeRoomId, useHevc = useHevc)
    }.getOrElse {
      if (useHevc) getOrCreateSession(safeRoomId, forceRefresh = true, allowFastResign = false, useHevc = false)
      else throw it
    }
    val playInfo = session.playInfo
    DouyuPlayInfo(
      cdns = playInfo.cdns,
      variants = playInfo.variants.map { DouyuPlayVariant(name = it.name, rate = it.rate, bit = it.bit) },
    )
  }

  suspend fun isLive(roomId: String): Boolean = withContext(Dispatchers.IO) {
    val safeRoomId = sanitizeRoomIdSegment(roomId)
    if (safeRoomId.isEmpty()) return@withContext false
    fetchRoomDetail(safeRoomId, currentDid()).second
  }

  private suspend fun fetchRoomDetail(roomId: String, did: String): Pair<String, Boolean> {
    val safeRoomId = sanitizeRoomIdSegment(roomId)
    val url = "https://www.douyu.com/betard/$safeRoomId"
    val httpResp = client.get(url) { douyuHeaders(safeRoomId, did) }
    if (!httpResp.status.isSuccess()) error("betard HTTP ${httpResp.status.value}")
    val text = httpResp.bodyAsText().trim()
    val resp = json.decodeFromString(DouyuBetardResponse.serializer(), text)
    val room = resp.room ?: error("Missing room data")
    val realRoomId = jsonElementToString(room.roomId)?.trim().orEmpty()
    if (realRoomId.isEmpty()) error("Invalid room_id")
    val showStatus = jsonElementToInt(room.showStatus) ?: 0
    val videoLoop = jsonElementToInt(room.videoLoop) ?: 0
    return realRoomId to (showStatus == 1 && videoLoop != 1)
  }

  private suspend fun signWithCachedScript(roomId: String, script: String, did: String): String {
    val ts = (System.currentTimeMillis() / 1000.0).roundToLong()
    return signer.signParams(
      homeH5EncScript = script,
      roomId = roomId,
      did = did,
      tsSeconds = ts,
    )
  }

  private suspend fun getHomeH5Enc(roomId: String, did: String): String {
    val safeRoomId = sanitizeRoomIdSegment(roomId)
    val httpResp = client.get("https://www.douyu.com/swf_api/homeH5Enc") {
      parameter("rids", safeRoomId)
      douyuHeaders(safeRoomId, did)
    }
    if (!httpResp.status.isSuccess()) error("homeH5Enc HTTP ${httpResp.status.value}")
    val text = httpResp.bodyAsText().trim()
    val resp = json.decodeFromString(DouyuHomeH5EncResponse.serializer(), text)
    if (resp.error != 0) error("homeH5Enc error: ${resp.error}")
    val key = "room$safeRoomId"
    return resp.data?.get(key) ?: error("Missing homeH5Enc data")
  }

  private fun cdnPriorityTier(cdn: String, preferredPrimary: String?): Int {
    val lower = cdn.lowercase()
    return when {
      lower.startsWith("scdn") -> 3 // Regional P2P sub-CDN (unstable, last resort)
      lower.startsWith("akm") -> 2 // Akamai overseas CDN (slow in mainland, fallback only)
      !preferredPrimary.isNullOrBlank() && lower == preferredPrimary.lowercase() -> 0 // Server GeoDNS top pick
      else -> 1 // Mainstream domestic CDNs (ws-h5, tct-h5, hw-h5, hs-h5, ali-h5) in GeoDNS order
    }
  }

  private suspend fun getPlayQualities(
    roomId: String,
    signData: String,
    did: String,
    useHevc: Boolean,
  ): InternalPlayInfo {
    val payload = buildQualityPayload(signData, useHevc)
    val url = "https://www.douyu.com/lapi/live/getH5Play/$roomId"
    val httpResp = client.post(url) {
      contentType(ContentType.Application.FormUrlEncoded)
      douyuHeaders(roomId, did)
      setBody(payload)
    }
    if (!httpResp.status.isSuccess()) error("getH5Play HTTP ${httpResp.status.value}")
    val text = httpResp.bodyAsText().trim()
    val resp = json.decodeFromString(DouyuH5PlayResponse.serializer(), text)

    if (resp.error != 0) error("getH5Play error ${resp.error}: ${resp.msg ?: "failed"}")
    val data = resp.data ?: error("No data field in response")

    val preferredCdn = data.rtmpCdn?.trim()?.takeIf { it.isNotEmpty() }
    val rawCdns = buildList {
      if (preferredCdn != null) add(preferredCdn)
      data.cdnsWithName.orEmpty().forEach { item ->
        val c = item.cdn?.trim().orEmpty()
        if (c.isNotEmpty()) add(c)
      }
    }.distinctBy { it.lowercase() }

    val cdns = rawCdns
      .withIndex()
      .sortedWith(
        compareBy(
          { cdnPriorityTier(it.value, preferredCdn) * 100 + CdnHealthTracker.scoreAdjustmentForKey("douyu:${it.value}") },
          { it.index },
        ),
      )
      .map { it.value }

    val variants = data.multirates.orEmpty().mapNotNull { raw ->
      val name = raw.name?.trim().orEmpty()
      val rate = raw.rate
      if (name.isEmpty() || rate == null) return@mapNotNull null
      DouyuRateVariant(name = name, rate = rate, bit = raw.bit)
    }
    val initialUrl = if (!data.rtmpUrl.isNullOrBlank() && !data.rtmpLive.isNullOrBlank()) {
      "${data.rtmpUrl}/${decodeHtmlEntities(data.rtmpLive)}"
    } else {
      null
    }
    val initialUrlCreatedAt = if (initialUrl != null) SystemClock.elapsedRealtime() else 0L
    return InternalPlayInfo(
      variants = variants,
      cdns = if (cdns.isNotEmpty()) cdns else listOf(DEFAULT_DOUYU_CDN),
      initialStreamUrl = initialUrl,
      initialCdn = preferredCdn,
      initialRate = data.rate,
      initialUrlCreatedAtElapsedMs = initialUrlCreatedAt,
    )
  }

  private suspend fun getPlayUrl(
    roomId: String,
    signData: String,
    rate: Int,
    cdn: String,
    did: String,
    useHevc: Boolean,
  ): String {
    val safeRoomId = sanitizeRoomIdSegment(roomId)
    val safeCdn = sanitizeRoomIdSegment(cdn)
    val hevcFlag = if (useHevc) 1 else 0
    val payload = "$signData&cdn=$safeCdn&rate=$rate&ver=$DOUYU_WEB_VER&iar=0&ive=0&hevc=$hevcFlag&fa=0"
    val url = "https://www.douyu.com/lapi/live/getH5Play/$safeRoomId"
    val httpResp = client.post(url) {
      contentType(ContentType.Application.FormUrlEncoded)
      douyuHeaders(safeRoomId, did)
      setBody(payload)
    }
    if (!httpResp.status.isSuccess()) error("getH5Play HTTP ${httpResp.status.value}")
    val text = httpResp.bodyAsText().trim()
    val resp = json.decodeFromString(DouyuH5PlayResponse.serializer(), text)

    if (resp.error != 0) error("getH5Play error ${resp.error}: ${resp.msg ?: "failed"}")
    val data = resp.data ?: error("No data field in response")
    val rtmpUrl = data.rtmpUrl ?: error("No rtmp_url field")
    val rtmpLive = data.rtmpLive?.let(::decodeHtmlEntities) ?: error("No rtmp_live field")
    val resolvedUrl = "$rtmpUrl/$rtmpLive"
    CdnHealthTracker.bindUrlToCdnTag(resolvedUrl, "douyu:$safeCdn")
    return resolvedUrl
  }

  private fun buildQualityPayload(signData: String, useHevc: Boolean): String {
    val hevcFlag = if (useHevc) 1 else 0
    return "$signData&cdn=&rate=-1&ver=$DOUYU_WEB_VER&iar=0&ive=0&hevc=$hevcFlag&fa=0"
  }

  private fun HttpRequestBuilder.douyuHeaders(roomId: String, did: String) {
    headers {
      set(HttpHeaders.Referrer, "https://www.douyu.com/$roomId")
      set(HttpHeaders.UserAgent, DOUYU_USER_AGENT)
      val cookie = buildEffectiveCookieHeader(did)
      if (!cookie.isNullOrBlank()) {
        set(HttpHeaders.Cookie, cookie)
      }
    }
  }

  private fun selectCdn(requested: String?, available: List<String>): String {
    val target = requested?.trim()?.lowercase().orEmpty()
    if (target.isNotEmpty()) {
      available.firstOrNull { it.lowercase() == target }?.let { return it }
    }
    // Dynamically re-rank available CDNs by live health so recently stalled CDNs are skipped automatically.
    return available
      .withIndex()
      .minByOrNull { (idx, cdnName) ->
        val tierPenalty = when {
          cdnName.lowercase().startsWith("scdn") -> 240
          cdnName.lowercase().startsWith("akm") -> 180
          else -> idx * 4
        }
        tierPenalty + CdnHealthTracker.scoreAdjustmentForKey("douyu:$cdnName")
      }?.value ?: DEFAULT_DOUYU_CDN
  }

  private fun resolveRate(quality: String?, variants: List<DouyuRateVariant>): Int? {
    if (variants.isEmpty()) return null
    val q = quality?.trim().orEmpty()
    if (q.isEmpty()) return null
    val lower = q.lowercase()

    q.toIntOrNull()?.let { requested ->
      return variants.firstOrNull { it.rate == requested }?.rate ?: requested
    }

    variants.firstOrNull { it.name.equals(q, ignoreCase = true) }?.let { return it.rate }

    val canonical = when {
      q.contains('原') || lower == "origin" -> "原画"
      q.contains('高') || lower == "high" -> "高清"
      q.contains('标') || lower == "standard" -> "标清"
      else -> q
    }
    variants.firstOrNull { it.name.equals(canonical, ignoreCase = true) }?.let { return it.rate }

    fun findByKeyword(vararg keywords: String): Int? {
      for (k in keywords) {
        variants.firstOrNull { it.name.contains(k) }?.let { return it.rate }
      }
      return null
    }

    return when (canonical) {
      "原画" -> {
        variants.firstOrNull { it.rate == 0 }?.rate
          ?: findByKeyword("原画", "蓝光8M", "蓝光")
          ?: variants.minOfOrNull { it.rate }
      }
      "高清" -> {
        findByKeyword("高清")
          ?: variants.firstOrNull { it.rate == 2 }?.rate
          ?: variants.firstOrNull { it.rate == 4 }?.rate
          ?: findByKeyword("蓝光4M", "蓝光")
          ?: findByKeyword("超清")
          ?: variants.filter { it.rate != 0 }.maxByOrNull { it.bit ?: 0 }?.rate
          ?: variants.filter { it.rate != 0 }.maxOfOrNull { it.rate }
      }
      "标清" -> {
        findByKeyword("标清")
          ?: findByKeyword("流畅")
          ?: findByKeyword("普清")
          ?: variants.firstOrNull { it.rate == 1 }?.rate
          ?: variants.filter { it.rate != 0 }.minByOrNull { it.bit ?: Int.MAX_VALUE }?.rate
          ?: variants.filter { it.rate != 0 }.minOfOrNull { it.rate }
      }
      else -> findByKeyword(canonical)
    }
  }

  private data class DouyuRateVariant(
    val name: String,
    val rate: Int,
    val bit: Int?,
  )

  private data class InternalPlayInfo(
    val variants: List<DouyuRateVariant>,
    val cdns: List<String>,
    val initialStreamUrl: String? = null,
    val initialCdn: String? = null,
    val initialRate: Int? = null,
    val initialUrlCreatedAtElapsedMs: Long = 0L,
  )

  private companion object {
    const val MAX_SESSION_CACHE_SIZE = 32
    const val SESSION_CACHE_TTL_MS = 45_000L
    const val SCRIPT_CACHE_TTL_MS = 10 * 60_000L
    const val DEFAULT_DOUYU_CDN = "ws-h5"
    const val DEFAULT_DOUYU_DID = "10000000000000000000000000001501"
    const val DOUYU_WEB_VER = "Douyu_223061205"
    const val DOUYU_USER_AGENT =
      "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/114.0.0.0 Safari/537.36 Edg/114.0.1823.43"
  }
}
