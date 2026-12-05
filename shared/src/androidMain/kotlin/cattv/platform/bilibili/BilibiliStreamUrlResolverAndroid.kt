package cattv.platform.bilibili

import android.os.SystemClock
import cattv.net.CdnHealthTracker
import cattv.ui.system.DeviceMediaCapabilities
import cattv.util.AppLog
import cattv.util.asIntOrNull
import cattv.util.asJsonArrayOrNull
import cattv.util.asJsonObjectOrNull
import cattv.util.asLongOrNull
import cattv.util.asStringOrNull
import cattv.util.sanitizeRoomIdSegment
import cattv.util.suspendRunCatching
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.headers
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

class BilibiliStreamUrlResolverAndroid(
  private val client: HttpClient,
  private val cookieProvider: () -> String?,
) {
  private val json = Json { ignoreUnknownKeys = true; isLenient = true }

  private data class CachedMaxQn(
    val qn: Int,
    val cachedAtElapsedMs: Long,
  )

  private val maxSdrQnCache = ConcurrentHashMap<String, CachedMaxQn>()

  private data class Candidate(
    val protocolName: String,
    val formatName: String,
    val codecName: String,
    val currentQn: Int,
    val acceptQn: List<Int>,
    val baseUrl: String,
    val host: String,
    val extra: String,
  )

  private suspend fun fetchCandidates(
    roomId: String,
    quality: Int,
    cookie: String,
    codecParam: String,
  ): List<Candidate> {
    val resp = client.get("https://api.live.bilibili.com/xlive/web-room/v2/index/getRoomPlayInfo") {
      parameter("room_id", roomId)
      parameter("protocol", "0,1")
      parameter("format", "0,1,2")
      parameter("codec", codecParam)
      parameter("qn", quality)
      parameter("platform", "web")
      headers {
        set("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36")
        set("Referer", "https://live.bilibili.com/")
        if (cookie.isNotEmpty()) set("Cookie", cookie)
      }
    }
    if (!resp.status.isSuccess()) error("B站播放地址请求失败: HTTP ${resp.status.value}")
    val text = resp.bodyAsText()

    val root = json.parseToJsonElement(text).asJsonObjectOrNull() ?: error("B站播放响应格式错误")
    val code = root["code"].asLongOrNull() ?: -1L
    if (code != 0L) error("B站播放地址获取失败: code=$code")

    val streams =
      root["data"].asJsonObjectOrNull()
        ?.get("playurl_info").asJsonObjectOrNull()
        ?.get("playurl").asJsonObjectOrNull()
        ?.get("stream").asJsonArrayOrNull()
        ?: error("B站播放数据为空（主播可能未开播）")

    fun candidatesOfStream(stream: JsonObject): List<Candidate> {
      val protocolName = stream["protocol_name"].asStringOrNull()?.lowercase().orEmpty()
      val formats = stream["format"].asJsonArrayOrNull() ?: return emptyList()
      return formats.flatMap { f ->
        val formatObj = f.asJsonObjectOrNull() ?: return@flatMap emptyList()
        val formatName = formatObj["format_name"].asStringOrNull()?.lowercase().orEmpty()
        val codecs = formatObj["codec"].asJsonArrayOrNull() ?: return@flatMap emptyList()
        codecs.flatMap { c ->
          val codecObj = c.asJsonObjectOrNull() ?: return@flatMap emptyList()
          val codecName = codecObj["codec_name"].asStringOrNull()?.lowercase().orEmpty()
          val currentQn = codecObj["current_qn"].asIntOrNull() ?: 0
          val acceptQn = codecObj["accept_qn"].asJsonArrayOrNull()?.mapNotNull { it.asIntOrNull() }.orEmpty()
          val baseUrl = codecObj["base_url"].asStringOrNull()?.trim().orEmpty()
          if (baseUrl.isBlank()) return@flatMap emptyList()
          val urlInfos = codecObj["url_info"].asJsonArrayOrNull() ?: return@flatMap emptyList()
          urlInfos.mapNotNull { infoEl ->
            val infoObj = infoEl.asJsonObjectOrNull() ?: return@mapNotNull null
            val host = infoObj["host"].asStringOrNull()?.trim().orEmpty()
            val extra = infoObj["extra"].asStringOrNull()?.trim().orEmpty()
            if (host.isBlank()) return@mapNotNull null
            Candidate(
              protocolName = protocolName,
              formatName = formatName,
              codecName = codecName,
              currentQn = currentQn,
              acceptQn = acceptQn,
              baseUrl = baseUrl,
              host = host,
              extra = extra,
            )
          }
        }
      }
    }

    return streams.flatMap { el -> el.asJsonObjectOrNull()?.let(::candidatesOfStream).orEmpty() }
  }

  suspend fun resolve(roomId: String, qn: Int? = null, preferHevc: Boolean = true): String = withContext(Dispatchers.IO) {
    val safeRoomId = sanitizeRoomIdSegment(roomId)
    if (safeRoomId.isEmpty()) error("无效的 B 站房间号")
    val cookie = cookieProvider()?.trim().orEmpty()
    val useHardwareHevc = preferHevc && DeviceMediaCapabilities.supportsHardwareHevc
    val useHardwareAv1 = preferHevc && DeviceMediaCapabilities.supportsHardwareAv1
    val codecParam = when {
      useHardwareHevc && useHardwareAv1 -> "0,1,2"
      useHardwareHevc -> "0,1"
      useHardwareAv1 -> "0,2"
      else -> "0"
    }

    fun isCodecAllowed(codecName: String): Boolean = when (codecName) {
      "avc" -> true
      "hevc" -> useHardwareHevc
      "av1" -> useHardwareAv1
      else -> false
    }

    // Use cached max SDR qn on reconnects/renewals so logged-in 2K/4K streams resolve in 1 RTT instead of 2.
    val now = SystemClock.elapsedRealtime()
    val cachedQn = if (qn == null && cookie.isNotEmpty()) {
      maxSdrQnCache[safeRoomId]?.takeIf { now - it.cachedAtElapsedMs <= MAX_QN_CACHE_TTL_MS }?.qn
    } else {
      null
    }
    val initialQuality = qn ?: cachedQn ?: 10000
    var all = fetchCandidates(roomId = safeRoomId, quality = initialQuality, cookie = cookie, codecParam = codecParam)
    if (all.isEmpty()) error("B站未解析到播放地址")

    // When auto-selecting quality and logged in, automatically upgrade up to 4K SDR (20000) / 2K (15000).
    // Intentionally exclude 25000 (真彩 HDR) & 30000 (杜比) from auto-upgrade so live streams don't trigger
    // uncalibrated HDR/Dolby Vision overexposure on smart TVs (users can still select them explicitly).
    if (qn == null && cookie.isNotEmpty()) {
      val allowedForUpgrade = all.filter { isCodecAllowed(it.codecName) }.ifEmpty { all }
      val maxSdrAccept = allowedForUpgrade.asSequence()
        .flatMap { it.acceptQn.asSequence() }
        .filter { it <= 20000 }
        .maxOrNull() ?: 0
      if (maxSdrAccept > 0) {
        if (maxSdrQnCache.size >= 64 && !maxSdrQnCache.containsKey(safeRoomId)) {
          maxSdrQnCache.entries.minByOrNull { it.value.cachedAtElapsedMs }?.key?.let { maxSdrQnCache.remove(it) }
        }
        maxSdrQnCache[safeRoomId] = CachedMaxQn(qn = maxSdrAccept, cachedAtElapsedMs = now)
      }
      val curBest = allowedForUpgrade.maxOfOrNull { it.currentQn } ?: 0
      if (maxSdrAccept > curBest && maxSdrAccept > initialQuality) {
        val upgraded = suspendRunCatching {
          fetchCandidates(roomId = safeRoomId, quality = maxSdrAccept, cookie = cookie, codecParam = codecParam)
        }.getOrNull()
        if (!upgraded.isNullOrEmpty()) {
          all = upgraded
        }
      }
    }

    val allowedCandidates = all.filter { isCodecAllowed(it.codecName) }
    val maxQnReturned = (if (allowedCandidates.isNotEmpty()) allowedCandidates else all).maxOfOrNull { it.currentQn } ?: 0

    fun score(c: Candidate): Int {
      val b = c.baseUrl.lowercase()
      val h = c.host.lowercase()
      val qnPenalty = if (maxQnReturned > 0 && c.currentQn < maxQnReturned) 200 else 0
      val cdnPenalty = when {
        h.contains("mcdn.bilivideo") -> 100
        h.contains("ov-gotcha") -> 40
        else -> 0
      }
      val healthPenalty = CdnHealthTracker.scoreAdjustmentForUrl(c.host)
      val codecPenalty = when (c.codecName) {
        "av1" -> if (useHardwareAv1) 0 else 500
        "hevc" -> when {
          useHardwareHevc && useHardwareAv1 -> 2
          useHardwareHevc -> 0
          else -> 500
        }
        "avc" -> if (useHardwareHevc || useHardwareAv1) 8 else 0
        else -> 500
      }
      val formatScore = when {
        c.formatName == "fmp4" -> 0
        c.formatName == "flv" || b.contains(".flv") -> 1
        c.formatName == "ts" || b.contains("index.m3u8") || b.contains(".m3u8") -> 4
        else -> 20
      }
      return qnPenalty + cdnPenalty + healthPenalty + codecPenalty + formatScore
    }

    val best = all.minBy { score(it) }
    val extraPart = best.extra.trimStart('?', '&')
    val base = best.baseUrl
    val joiner = when {
      extraPart.isEmpty() -> ""
      base.endsWith("?") || base.endsWith("&") -> ""
      base.contains("?") -> "&"
      else -> "?"
    }
    val finalUrl = buildString {
      append(best.host.trimEnd('/'))
      append(base)
      if (extraPart.isNotEmpty()) {
        append(joiner)
        append(extraPart)
      }
    }
    AppLog.i(
      "CatTV-Bilibili",
      "selected roomId=$safeRoomId loggedIn=${cookie.isNotEmpty()} qn=${best.currentQn} accept=${best.acceptQn} codec=${best.codecName} fmt=${best.formatName} host=${best.host}",
    )
    finalUrl
  }

  private companion object {
    const val MAX_QN_CACHE_TTL_MS = 5 * 60_000L
  }
}
