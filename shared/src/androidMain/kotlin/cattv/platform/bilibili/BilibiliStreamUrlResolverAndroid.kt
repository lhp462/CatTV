package cattv.platform.bilibili

import cattv.net.CdnHealthTracker
import cattv.ui.system.DeviceMediaCapabilities
import cattv.util.AppLog
import cattv.util.suspendRunCatching
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.headers
import io.ktor.client.statement.bodyAsText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

class BilibiliStreamUrlResolverAndroid(
  private val client: HttpClient,
  private val cookieProvider: () -> String?,
) {
  private val json = Json { ignoreUnknownKeys = true; isLenient = true }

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

  private fun JsonElement?.stringValueOrNull(): String? {
    val p = this as? kotlinx.serialization.json.JsonPrimitive ?: return null
    if (p is JsonNull) return null
    return p.content
  }

  private fun JsonElement?.longValueOrNull(): Long? {
    return (this as? kotlinx.serialization.json.JsonPrimitive)?.longOrNull
  }

  private suspend fun fetchCandidates(
    roomId: String,
    quality: Int,
    cookie: String,
    codecParam: String,
  ): List<Candidate> {
    val url =
      "https://api.live.bilibili.com/xlive/web-room/v2/index/getRoomPlayInfo?room_id=$roomId&protocol=0,1&format=0,1,2&codec=$codecParam&qn=$quality&platform=web"
    val text = client.get(url) {
      headers {
        append("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36")
        append("Referer", "https://live.bilibili.com/")
        if (cookie.isNotEmpty()) append("Cookie", cookie)
      }
    }.bodyAsText()

    val root = json.parseToJsonElement(text).jsonObject
    val code = root["code"].longValueOrNull() ?: -1L
    if (code != 0L) error("B站播放地址获取失败: code=$code")

    val streams =
      root["data"]?.jsonObject
        ?.get("playurl_info")?.jsonObject
        ?.get("playurl")?.jsonObject
        ?.get("stream")?.jsonArray
        ?: error("B站播放数据为空")

    fun candidatesOfStream(stream: JsonObject): List<Candidate> {
      val protocolName = stream["protocol_name"].stringValueOrNull()?.lowercase().orEmpty()
      val formats = stream["format"]?.jsonArray ?: return emptyList()
      return formats.flatMap { f ->
        val formatObj = f.jsonObject
        val formatName = formatObj["format_name"].stringValueOrNull()?.lowercase().orEmpty()
        val codecs = formatObj["codec"]?.jsonArray ?: return@flatMap emptyList()
        codecs.flatMap { c ->
          val codecObj = c.jsonObject
          val codecName = codecObj["codec_name"].stringValueOrNull()?.lowercase().orEmpty()
          val currentQn = codecObj["current_qn"]?.jsonPrimitive?.intOrNull ?: 0
          val acceptQn = codecObj["accept_qn"]?.jsonArray?.mapNotNull { it.jsonPrimitive.intOrNull }.orEmpty()
          val baseUrl = codecObj["base_url"].stringValueOrNull()?.trim().orEmpty()
          if (baseUrl.isBlank()) return@flatMap emptyList()
          val urlInfos = codecObj["url_info"]?.jsonArray ?: return@flatMap emptyList()
          urlInfos.mapNotNull { infoEl ->
            val infoObj = infoEl.jsonObject
            val host = infoObj["host"].stringValueOrNull()?.trim().orEmpty()
            val extra = infoObj["extra"].stringValueOrNull()?.trim().orEmpty()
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

    return streams.flatMap { candidatesOfStream(it.jsonObject) }
  }

  suspend fun resolve(roomId: String, qn: Int? = null, preferHevc: Boolean = true): String {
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

    val initialQuality = qn ?: 10000
    var all = fetchCandidates(roomId = roomId, quality = initialQuality, cookie = cookie, codecParam = codecParam)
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
      val curBest = allowedForUpgrade.maxOfOrNull { it.currentQn } ?: 0
      if (maxSdrAccept > curBest && maxSdrAccept > initialQuality) {
        val upgraded = suspendRunCatching {
          fetchCandidates(roomId = roomId, quality = maxSdrAccept, cookie = cookie, codecParam = codecParam)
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
      // Always prefer the highest actual returned quality tier among allowed/hardware-supported codecs.
      val qnPenalty = if (maxQnReturned > 0 && c.currentQn < maxQnReturned) 200 else 0
      // Deprioritize Bilibili P2P mcdn / ov-gotcha nodes which frequently throttle and stutter on Android TV.
      val cdnPenalty = when {
        h.contains("mcdn.bilivideo") -> 100
        h.contains("ov-gotcha") -> 40
        else -> 0
      }
      // Factor live CDN node health (recent TTFB / stall history) so congested edge servers are avoided automatically.
      val healthPenalty = CdnHealthTracker.scoreAdjustmentForUrl(c.host)
      // Unsupported codec penalty (500) strictly outweighs qnPenalty (200) so devices without hardware HEVC/AV1
      // never fall back to software decoding just because an unsupported codec returned a higher qn.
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
      // fmp4 HLS supports AV1 & HEVC natively in Media3 and avoids MPEG-TS 188B overhead; FLV uses HevcFlvExtractor.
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
      "selected roomId=$roomId loggedIn=${cookie.isNotEmpty()} qn=${best.currentQn} accept=${best.acceptQn} codec=${best.codecName} fmt=${best.formatName} host=${best.host}",
    )
    return finalUrl
  }
}
