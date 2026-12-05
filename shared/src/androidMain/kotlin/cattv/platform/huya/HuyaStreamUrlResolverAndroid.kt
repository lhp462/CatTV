package cattv.platform.huya

import android.os.SystemClock
import cattv.net.CdnHealthTracker
import cattv.net.redactUrlQuery
import cattv.repo.DouyuPlayInfo
import cattv.repo.DouyuPlayVariant
import cattv.ui.system.DeviceMediaCapabilities
import cattv.util.AppLog
import cattv.util.asIntOrNull
import cattv.util.asJsonArrayOrNull
import cattv.util.asJsonObjectOrNull
import cattv.util.asStringOrNull
import cattv.util.sanitizeRoomIdSegment
import cattv.util.suspendRunCatching
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.headers
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class HuyaStreamUrlResolverAndroid(
  private val client: HttpClient,
) {
  companion object {
    private const val IOS_MOBILE_UA =
      "Mozilla/5.0 (iPhone; CPU iPhone OS 17_4 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.4 Mobile/15E148 Safari/604.1"
    private const val DESKTOP_UA =
      "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"

    private const val HUYA_WEBH5_COOKIE = "huya_ua=webh5&0.1.0&websocket"
    private const val SESSION_CACHE_TTL_MS = 45_000L
    private const val MAX_STREAM_CACHE_SIZE = 32
    private val STREAM_JSON_REGEX = Regex("(?s)stream:\\s*(\\{\"data\".*?),\"iWebDefaultBitRate\"")
  }

  private val json = Json { ignoreUnknownKeys = true; isLenient = true }

  private data class ParsedHuyaStream(
    val candidates: List<RawCandidate>,
    val variants: List<DouyuPlayVariant>,
    val supportsHevc: Boolean,
    val createdAtElapsedMs: Long,
  )

  private data class RawCandidate(
    val cdn: String,
    val flvUrl: String,
    val streamName: String,
    val suffix: String,
    val antiCode: String,
  )

  private val streamCache = ConcurrentHashMap<String, ParsedHuyaStream>()
  private val roomMutexes = Array(32) { Mutex() }

  private fun mutexForRoom(key: String): Mutex =
    roomMutexes[(key.hashCode() and 0x7FFFFFFF) % roomMutexes.size]

  private fun trimStreamCache(nowElapsedMs: Long) {
    if (streamCache.size <= MAX_STREAM_CACHE_SIZE) return
    val cutoff = nowElapsedMs - SESSION_CACHE_TTL_MS
    streamCache.entries.removeIf { it.value.createdAtElapsedMs < cutoff }
    if (streamCache.size <= MAX_STREAM_CACHE_SIZE) return
    val targetSize = (MAX_STREAM_CACHE_SIZE * 3) / 4
    val toRemove = (streamCache.size - targetSize).coerceAtLeast(1)
    streamCache.entries
      .sortedBy { it.value.createdAtElapsedMs }
      .take(toRemove)
      .forEach { streamCache.remove(it.key, it.value) }
  }

  private fun JsonElement?.stringValueOrNull(): String? {
    val p = this as? kotlinx.serialization.json.JsonPrimitive ?: return null
    if (p is JsonNull) return null
    return p.content
  }

  private fun md5Hex(input: String): String {
    val bytes = MessageDigest.getInstance("MD5").digest(input.toByteArray())
    val sb = StringBuilder(bytes.size * 2)
    for (b in bytes) sb.append(String.format("%02x", b))
    return sb.toString()
  }

  /**
   * Unconditionally downgrades Huya FLV stream URLs from HTTPS to HTTP: initial hosts like
   * `al.flv.huya.com` / `tx.flv.huya.com` 302-redirect to underscore edge hosts whose TLS
   * certificates fail Android hostname/SNI verification.
   */
  private fun normalizePlayScheme(url: String): String {
    return if (url.startsWith("https://", ignoreCase = true)) {
      "http://" + url.substring(8)
    } else {
      url
    }
  }

  private fun parseQuery(qs: String): Map<String, String> {
    val trimmed = qs.trim().trimStart('?', '&')
    if (trimmed.isBlank()) return emptyMap()
    return trimmed.split('&')
      .mapNotNull { kv ->
        val idx = kv.indexOf('=')
        if (idx <= 0) return@mapNotNull null
        val k = kv.substring(0, idx)
        val v = kv.substring(idx + 1)
        k to v
      }.toMap()
  }

  private fun urlDecodeOnce(s: String): String {
    return runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)
  }

  private fun currentMillis(): Long = System.currentTimeMillis()

  private suspend fun fetchHtml(roomId: String, useMobileHeaders: Boolean): String {
    val safeRoomId = sanitizeRoomIdSegment(roomId)
    val url = "https://www.huya.com/$safeRoomId"
    val resp = client.get(url) {
      headers {
        if (useMobileHeaders) {
          set("User-Agent", IOS_MOBILE_UA)
          append("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
          append("Referer", "https://m.huya.com/")
        } else {
          set("User-Agent", DESKTOP_UA)
          append("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
          append("Referer", "https://www.huya.com/")
        }
        set("Accept-Language", "zh-CN,zh;q=0.9,en-US;q=0.6,en;q=0.4")
        append("Cookie", HUYA_WEBH5_COOKIE)
      }
    }
    if (!resp.status.isSuccess()) error("Huya HTML HTTP ${resp.status.value}")
    return resp.bodyAsText()
  }

  suspend fun isLive(roomId: String): Boolean = withContext(Dispatchers.IO) {
    val safeRoomId = sanitizeRoomIdSegment(roomId)
    if (safeRoomId.isEmpty()) return@withContext false

    // Fast path: lightweight profileRoom JSON (~2 KB) instead of downloading 1-2 MB HTML twice for offline rooms.
    val fromProfile = suspendRunCatching {
      val resp = client.get("https://mp.huya.com/cache.php") {
        parameter("m", "Live")
        parameter("do", "profileRoom")
        parameter("roomid", safeRoomId)
        headers { set("User-Agent", DESKTOP_UA) }
      }
      if (!resp.status.isSuccess()) return@suspendRunCatching null
      val root = json.parseToJsonElement(resp.bodyAsText()).asJsonObjectOrNull() ?: return@suspendRunCatching null
      val data = root["data"].asJsonObjectOrNull() ?: return@suspendRunCatching null
      data["profileInfo"].asJsonObjectOrNull()?.get("uid").asStringOrNull()?.let { uid ->
        HuyaHerouiAlgo.primeAyyuid(safeRoomId, uid)
      }
      val liveStatus = data["liveStatus"].asStringOrNull()?.trim()
      when {
        liveStatus.equals("ON", ignoreCase = true) -> true
        liveStatus.equals("OFF", ignoreCase = true) || liveStatus.equals("REPLAY", ignoreCase = true) -> false
        else -> null
      }
    }.getOrNull()
    if (fromProfile != null) return@withContext fromProfile

    fun hasCandidates(html: String): Boolean {
      val match = STREAM_JSON_REGEX.find(html) ?: return false
      val jsonStr = match.groupValues[1] + "}"
      val value = runCatching { json.parseToJsonElement(jsonStr).asJsonObjectOrNull() }.getOrNull() ?: return false
      val dataList = value["data"].asJsonArrayOrNull() ?: return false
      val first = dataList.firstOrNull().asJsonObjectOrNull() ?: return false
      val streamInfoList = first["gameStreamInfoList"].asJsonArrayOrNull() ?: return false
      return streamInfoList.isNotEmpty()
    }

    val htmlDesktop = suspendRunCatching { fetchHtml(roomId = safeRoomId, useMobileHeaders = false) }.getOrNull()
    if (htmlDesktop != null && hasCandidates(htmlDesktop)) return@withContext true
    val htmlMobile = suspendRunCatching { fetchHtml(roomId = safeRoomId, useMobileHeaders = true) }.getOrNull()
    htmlMobile != null && hasCandidates(htmlMobile)
  }

  private fun generateWebAntiCode(streamName: String, antiCode: String, codec: String, cdn: String): String {
    val sanitized = antiCode.replace("&amp;", "&")
    val params = parseQuery(sanitized)
    val fmValue = params["fm"] ?: error("missing fm in anti code")
    val rawCtype = params["ctype"] ?: error("missing ctype in anti code")
    val rawFs = params["fs"] ?: error("missing fs in anti code")

    // Apply Tencent CDN (`tx`) ctype & fs remapping BEFORE hashing `wsSecretHash` so wsSecret matches the final URL.
    val isTx = cdn.equals("tx", ignoreCase = true)
    val ctype = if (isTx && rawCtype == "tars_mp") "huya_webh5" else rawCtype
    val fs = if (isTx && rawFs == "bhct") "bgct" else rawFs

    // URLDecoder turns literal '+' into space; restore '+' and use MimeDecoder for tolerance.
    val fmDecoded = urlDecodeOnce(fmValue).replace(' ', '+')
    val fmPlain = String(Base64.getMimeDecoder().decode(fmDecoded))
    val wsPrefix = fmPlain.split('_').firstOrNull().orEmpty()
    if (wsPrefix.isBlank()) error("failed to derive wsSecret prefix")

    val paramsT = 100L
    val sdkVersion = 2403051612L
    val t13 = currentMillis()
    val sdkSid = t13

    val uid = 1_400_000_000_000L + abs(Random.nextLong()) % 10_000_000_000L
    val seqId = uid + sdkSid
    val wsTime = java.lang.Long.toHexString((t13 + 110_624L) / 1000L)

    val uuidSeed = (t13 % 10_000_000_000L) * 1000L + (abs(Random.nextLong()) % 1000L)
    val initUuid = uuidSeed % 4_294_967_295L

    val wsSecretHash = md5Hex("$seqId|$ctype|$paramsT")
    val wsSecretPlain = "${wsPrefix}_${uid}_${streamName}_${wsSecretHash}_${wsTime}"
    val wsSecretMd5 = md5Hex(wsSecretPlain)

    val parts = listOf(
      "wsSecret" to wsSecretMd5,
      "wsTime" to wsTime,
      "seqid" to seqId.toString(),
      "ctype" to ctype,
      "ver" to "1",
      "fs" to fs,
      "uuid" to initUuid.toString(),
      "u" to uid.toString(),
      "t" to paramsT.toString(),
      "sv" to sdkVersion.toString(),
      "sdk_sid" to sdkSid.toString(),
      "codec" to codec,
    )
    return parts.joinToString("&") { (k, v) -> "$k=$v" }
  }

  private fun parseStreamFromHtml(html: String, roomId: String? = null): Triple<List<RawCandidate>, List<DouyuPlayVariant>, Boolean> {
    if (!roomId.isNullOrBlank()) {
      HuyaHerouiAlgo.extractAyyuidFromHtml(html)?.let { HuyaHerouiAlgo.primeAyyuid(roomId, it) }
    }
    val match = STREAM_JSON_REGEX.find(html) ?: return Triple(emptyList(), emptyList(), false)
    val jsonStr = match.groupValues[1] + "}"
    val value = runCatching { json.parseToJsonElement(jsonStr).asJsonObjectOrNull() }.getOrNull()
      ?: return Triple(emptyList(), emptyList(), false)
    val dataList = value["data"].asJsonArrayOrNull() ?: return Triple(emptyList(), emptyList(), false)
    val first = dataList.firstOrNull().asJsonObjectOrNull() ?: return Triple(emptyList(), emptyList(), false)
    val streamInfoList = first["gameStreamInfoList"].asJsonArrayOrNull() ?: return Triple(emptyList(), emptyList(), false)

    val candidates = streamInfoList.mapNotNull { item ->
      val obj = item.asJsonObjectOrNull() ?: return@mapNotNull null
      val cdn = obj["sCdnType"].asStringOrNull()?.trim().orEmpty()
      val flvUrl = obj["sFlvUrl"].asStringOrNull().orEmpty()
      val streamName = obj["sStreamName"].asStringOrNull().orEmpty()
      val suffix = obj["sFlvUrlSuffix"].asStringOrNull().orEmpty()
      val anti = obj["sFlvAntiCode"].asStringOrNull().orEmpty()
      if (flvUrl.isBlank() || streamName.isBlank() || suffix.isBlank() || anti.isBlank()) return@mapNotNull null
      RawCandidate(
        cdn = cdn,
        flvUrl = flvUrl,
        streamName = streamName,
        suffix = suffix,
        antiCode = anti,
      )
    }

    var anyHevcBitrate = false
    val multiStream = value["vMultiStreamInfo"].asJsonArrayOrNull().orEmpty().mapNotNull { el ->
      val obj = el.asJsonObjectOrNull() ?: return@mapNotNull null
      val name = obj["sDisplayName"].asStringOrNull()?.trim().orEmpty()
      val bitRate = obj["iBitRate"].asIntOrNull() ?: return@mapNotNull null
      val hevcBitRate = obj["iHEVCBitRate"].asIntOrNull() ?: -1
      if (hevcBitRate >= 0) anyHevcBitrate = true
      if (name.isBlank()) return@mapNotNull null
      DouyuPlayVariant(name = name, rate = bitRate, bit = bitRate)
    }

    return Triple(candidates, multiStream, anyHevcBitrate)
  }

  private fun baseCdnScore(cdn: String): Int = when (cdn.lowercase()) {
    // Android 上部分 CDN 可能 302 到带 '_' 的域名，优先选择稳定性更好的线路
    "al" -> 0
    "hs" -> 4
    "hw" -> 8
    "tx" -> 12
    else -> 20
  }

  private suspend fun getOrFetchParsedStream(roomId: String, forceRefresh: Boolean = false): ParsedHuyaStream {
    val key = roomId.trim()
    val now = SystemClock.elapsedRealtime()
    if (!forceRefresh) {
      streamCache[key]?.takeIf { now - it.createdAtElapsedMs <= SESSION_CACHE_TTL_MS }?.let { return it }
    }

    val mutex = mutexForRoom(key)
    return mutex.withLock {
      val nowLocked = SystemClock.elapsedRealtime()
      if (!forceRefresh) {
        streamCache[key]?.takeIf { nowLocked - it.createdAtElapsedMs <= SESSION_CACHE_TTL_MS }?.let { return@withLock it }
      }

      val htmlDesktop = suspendRunCatching { fetchHtml(roomId = key, useMobileHeaders = false) }.getOrNull()
      val desktopParsed = htmlDesktop?.let { parseStreamFromHtml(it, roomId = key) }
      val (rawCandidates, variants, supportsHevc) = if (desktopParsed != null && desktopParsed.first.isNotEmpty()) {
        desktopParsed
      } else {
        val htmlMobile = fetchHtml(roomId = key, useMobileHeaders = true)
        parseStreamFromHtml(htmlMobile, roomId = key)
      }

      val sortedCandidates = rawCandidates.sortedBy { c ->
        baseCdnScore(c.cdn) + candidateHealthScore(c)
      }

      val createdAt = SystemClock.elapsedRealtime()
      val entry = ParsedHuyaStream(
        candidates = sortedCandidates,
        variants = variants,
        supportsHevc = supportsHevc,
        createdAtElapsedMs = createdAt,
      )
      if (sortedCandidates.isNotEmpty()) {
        streamCache[key] = entry
        trimStreamCache(createdAt)
      }
      entry
    }
  }

  private fun candidateHealthScore(c: RawCandidate): Int {
    // Distinguish proven-healthy host (0) from unknown host (null) so healthy nodes don't fall back to CDN-wide penalties.
    return CdnHealthTracker.scoreAdjustmentForUrlOrNull(c.flvUrl)
      ?: CdnHealthTracker.scoreAdjustmentForKey("huya:${c.cdn}")
  }

  suspend fun fetchPlayInfo(roomId: String): DouyuPlayInfo = withContext(Dispatchers.IO) {
    val parsed = getOrFetchParsedStream(roomId)
    DouyuPlayInfo(
      cdns = parsed.candidates.map { it.cdn }.filter { it.isNotBlank() }.distinct(),
      variants = parsed.variants,
    )
  }

  suspend fun resolve(
    roomId: String,
    quality: String? = null,
    cdn: String? = null,
    forceRefresh: Boolean = false,
    preferHevc: Boolean = true,
  ): String = withContext(Dispatchers.IO) {
    val parsed = getOrFetchParsedStream(roomId, forceRefresh = forceRefresh)
    val candidates = parsed.candidates

    val requestedCdn = cdn?.trim()?.takeIf { it.isNotBlank() }
    val selected = (if (requestedCdn != null) {
      candidates.firstOrNull { it.cdn.equals(requestedCdn, ignoreCase = true) }
    } else {
      candidates.minByOrNull { c ->
        baseCdnScore(c.cdn) + candidateHealthScore(c)
      }
    }) ?: candidates.firstOrNull() ?: error("虎牙未找到可用播放地址")

    val useHevc = preferHevc && parsed.supportsHevc && DeviceMediaCapabilities.supportsHardwareHevc
    val codec = if (useHevc) "265" else "264"
    val antiParams = generateWebAntiCode(selected.streamName, selected.antiCode, codec = codec, cdn = selected.cdn)
    val base = normalizePlayScheme("${selected.flvUrl.trimEnd('/')}/${selected.streamName}.${selected.suffix}?$antiParams")

    val ratio = quality?.trim()?.toIntOrNull()
    val finalUrl = if (ratio != null && ratio > 0) "$base&ratio=$ratio" else base
    CdnHealthTracker.bindUrlToCdnTag(finalUrl, "huya:${selected.cdn}")
    AppLog.i("CatTV-Huya", "selected stream roomId=$roomId cdn=${selected.cdn} codec=$codec ratio=$ratio url=${redactUrlQuery(finalUrl)}")
    finalUrl
  }
}
