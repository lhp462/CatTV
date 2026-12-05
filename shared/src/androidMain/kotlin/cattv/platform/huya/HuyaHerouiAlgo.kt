package cattv.platform.huya

import cattv.net.awaitCancellable
import cattv.util.sanitizeRoomIdSegment
import cattv.util.suspendRunCatching
import java.net.URI
import java.nio.charset.Charset
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request

internal data class HuyaWsInfo(
  val wsUrl: String,
  val registerPayload: ByteArray,
  val ayyuid: String,
)

internal data class HuyaChatDecoded(
  val user: String,
  val content: String,
)

/**
 * Huya danmaku algorithm ported 1:1 from `huya-danmaku-kotlin` (CatTV-heroui aligned).
 */
internal object HuyaHerouiAlgo {
  private const val WS_URL = "wss://cdnws.api.huya.com"

  private val json = Json { ignoreUnknownKeys = true; isLenient = true }
  private val TT_PROFILE_INFO_REGEX = Regex("""var\s+TT_PROFILE_INFO\s*=\s*(\{[\s\S]*?\});""")
  private val LP_REGEX = Regex("""\\?"lp\\?"\s*:\s*\\?"?(\d+)\\?"?""")
  private val AYYUID_REGEX = Regex("""\\?"ayyuid\\?"\s*:\s*\\?"?(\d+)\\?"?""")
  private val YYUID_REGEX = Regex("""\\?"yyuid\\?"\s*:\s*\\?"?(\d+)\\?"?""")
  private val PREFERRED_UID_KEYS = arrayOf("ayyuid", "lp", "yyuid")
  private val ayyuidCache = ConcurrentHashMap<String, String>()

  fun primeAyyuid(roomId: String, ayyuid: String?) {
    val rid = sanitizeRoomIdSegment(roomId)
    val uid = ayyuid?.trim()
    if (rid.isEmpty() || !isValidNumericUid(uid)) return
    if (ayyuidCache.size >= 64 && !ayyuidCache.containsKey(rid)) {
      ayyuidCache.keys.firstOrNull()?.let { ayyuidCache.remove(it) }
    }
    ayyuidCache[rid] = uid!!
  }

  suspend fun fetchWsInfo(client: OkHttpClient, roomIdOrUrl: String): HuyaWsInfo {
    val rid = sanitizeRoomIdSegment(roomIdOrUrl.toRoomId()).ifEmpty { error("Invalid Huya room id") }
    val ayyuid = resolveAyyuidFast(client, rid)
    val topics = listOf("live:$ayyuid", "chat:$ayyuid")

    val inner = Tars.Output()
      .writeStringList(0, topics)
      .writeString(1, "")
      .toByteArray()

    val reg = Tars.Output()
      .writeInt32(0, 16)
      .writeBytes(1, inner)
      .toByteArray()

    return HuyaWsInfo(wsUrl = WS_URL, registerPayload = reg, ayyuid = ayyuid)
  }

  private fun decodeMessageNotice(data: ByteArray, start: Int, len: Int): HuyaChatDecoded? {
    if (len <= 0 || start < 0 || len > data.size - start) return null
    val payloadInput = Tars.Input(data, start, start + len)
    val user = payloadInput.readStruct(0, required = false) { sr ->
      val nameRange = sr.readStringSliceRange(2)
      if (nameRange > 0L) {
        decodeBestEffortSlice(data, (nameRange ushr 32).toInt(), nameRange.toInt())
      } else {
        ""
      }
    }.orEmpty()

    val textRange = payloadInput.readStringSliceRange(3)
    val text = if (textRange > 0L) {
      decodeBestEffortSlice(data, (textRange ushr 32).toInt(), textRange.toInt())
    } else {
      ""
    }

    if (text.isBlank()) return null
    val nick = user.ifBlank { "匿名" }
    return HuyaChatDecoded(user = nick, content = text)
  }

  /**
   * Decodes both legacy single push (`top == 7`, `EWSCmdS2C_MsgPushReq`) and modern batch push
   * (`top == 22`, `EWSCmdS2C_MsgPushReq_V2` with `tag 1 = List<WSMsgItem>`).
   */
  fun decodeChats(data: ByteArray): List<HuyaChatDecoded> {
    val ios = Tars.Input(data, 0, data.size)
    val top = ios.readInt32(0, required = false, defaultValue = -1)
    if (top != 7 && top != 22) return emptyList()

    val b1Range = ios.readSimpleBytesSliceRange(1)
    if (b1Range < 0L) return emptyList()
    val b1Start = (b1Range ushr 32).toInt()
    val b1Len = b1Range.toInt()
    if (b1Len <= 0 || b1Start < 0 || b1Len > data.size - b1Start) return emptyList()

    val inner = Tars.Input(data, b1Start, b1Start + b1Len)
    return if (top == 7) {
      val nested = inner.readInt64(1, required = false, defaultValue = -1L)
      if (nested != 1400L) return emptyList()
      val b2Range = inner.readSimpleBytesSliceRange(2)
      if (b2Range < 0L) return emptyList()
      val decoded = decodeMessageNotice(data, (b2Range ushr 32).toInt(), b2Range.toInt())
      if (decoded != null) listOf(decoded) else emptyList()
    } else {
      // top == 22: WSPushMessage_V2 { 0: sGroupId (string), 1: vMsgItem (list<WSMsgItem>) }
      val out = ArrayList<HuyaChatDecoded>()
      inner.forEachStructInList(1) { item ->
        val uri = item.readInt64(0, defaultValue = -1L)
        if (uri == 1400L) {
          val msgRange = item.readSimpleBytesSliceRange(1)
          if (msgRange > 0L) {
            decodeMessageNotice(data, (msgRange ushr 32).toInt(), msgRange.toInt())?.let(out::add)
          }
        }
      }
      out
    }
  }

  fun peekCmds(data: ByteArray): Pair<Int?, Int?> {
    val ios = Tars.Input(data, 0, data.size)
    val top = ios.readInt32(0, required = false, defaultValue = -1)
    if (top == 22) return top to 22
    val b1Range = ios.readSimpleBytesSliceRange(1)
    val nested = if (b1Range > 0L) {
      val s = (b1Range ushr 32).toInt()
      val l = b1Range.toInt()
      if (s >= 0 && l > 0 && l <= data.size - s) {
        val inner = Tars.Input(data, s, s + l)
        runCatching { inner.readInt64(1, required = false, defaultValue = -1L).toInt() }.getOrNull()
      } else {
        null
      }
    } else {
      null
    }
    return top to nested
  }

  private val GBK_CHARSET: Charset by lazy { Charset.forName("GBK") }

  private fun decodeBestEffortSlice(bytes: ByteArray, offset: Int, length: Int): String {
    if (length <= 0) return ""
    val utf8 = String(bytes, offset, length, Charsets.UTF_8)
    if (!utf8.contains('\uFFFD')) return utf8
    val gbk = String(bytes, offset, length, GBK_CHARSET)
    val utf8Bad = utf8.count { it == '\uFFFD' }
    val gbkBad = gbk.count { it == '\uFFFD' }
    return if (gbkBad < utf8Bad) gbk else utf8
  }

  private fun isValidNumericUid(value: String?): Boolean {
    if (value.isNullOrBlank() || value == "0") return false
    return value.all { it.isDigit() }
  }

  private suspend fun resolveAyyuidFast(client: OkHttpClient, rid: String): String {
    ayyuidCache[rid]?.let { return it }

    // 1. Try lightweight profileRoom JSON first (~2-5 KB) instead of downloading the full 500KB-1MB HTML page.
    val api = "https://mp.huya.com/cache.php?m=Live&do=profileRoom&roomid=$rid"
    val fromApi = suspendRunCatching {
      val body = fetchText(client, api, headers = mapOf("User-Agent" to genUa()))
      val j = json.parseToJsonElement(body)
      findUidInJson(j)
    }.getOrNull()
    if (isValidNumericUid(fromApi)) {
      primeAyyuid(rid, fromApi)
      return fromApi!!
    }

    // 2. Fallback to desktop room HTML scrape if profileRoom did not contain a numeric uid.
    val page = fetchText(
      client,
      "https://www.huya.com/$rid",
      headers = mapOf(
        "User-Agent" to genUa(),
        "Referer" to "https://www.huya.com/",
      ),
    )
    val fromPage = extractAyyuidFromHtml(page)
    if (isValidNumericUid(fromPage)) {
      primeAyyuid(rid, fromPage)
      return fromPage!!
    }
    return rid
  }

  internal fun extractAyyuidFromHtml(page: String): String? {
    TT_PROFILE_INFO_REGEX
      .find(page)
      ?.groupValues
      ?.getOrNull(1)
      ?.let { raw ->
        runCatching {
          val j = json.parseToJsonElement(raw)
          (j as? JsonObject)?.get("lp")?.asString()?.trim()?.takeIf { isValidNumericUid(it) }
        }.getOrNull()
      }
      ?.let { return it }

    LP_REGEX.find(page)?.groupValues?.getOrNull(1)?.takeIf { isValidNumericUid(it) }?.let { return it }
    AYYUID_REGEX.find(page)?.groupValues?.getOrNull(1)?.takeIf { isValidNumericUid(it) }?.let { return it }
    YYUID_REGEX.find(page)?.groupValues?.getOrNull(1)?.takeIf { isValidNumericUid(it) }?.let { return it }
    return null
  }

  private fun findUidInJson(v: JsonElement): String? {
    for (preferredKey in PREFERRED_UID_KEYS) {
      findNumericKeyInJson(v, preferredKey)?.let { return it }
    }
    return findNumericKeyInJson(v, "uid")
  }

  private fun findNumericKeyInJson(v: JsonElement, targetKey: String): String? {
    return when (v) {
      is JsonObject -> {
        for ((k, value) in v) {
          if (k.equals(targetKey, ignoreCase = true)) {
            val candidate = value.asString()?.trim()
            if (isValidNumericUid(candidate)) return candidate
          }
        }
        for ((_, value) in v) {
          findNumericKeyInJson(value, targetKey)?.let { return it }
        }
        null
      }
      is JsonArray -> v.firstNotNullOfOrNull { findNumericKeyInJson(it, targetKey) }
      else -> null
    }
  }

  private fun JsonElement.asString(): String? = when (this) {
    is JsonNull -> null
    is JsonPrimitive -> content
    else -> null
  }

  private fun genUa(): String =
    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

  private suspend fun fetchText(client: OkHttpClient, url: String, headers: Map<String, String> = emptyMap()): String {
    val reqBuilder = Request.Builder().url(url)
    headers.forEach { (k, v) -> reqBuilder.header(k, v) }
    return client.newCall(reqBuilder.build()).awaitCancellable().use { resp ->
      if (!resp.isSuccessful) error("HTTP ${resp.code} for $url")
      withContext(Dispatchers.IO) { resp.body?.string() ?: "" }
    }
  }

  private fun String.toRoomId(): String {
    if (startsWith("http", ignoreCase = true)) {
      val u = URI(this)
      val p = u.path.trim('/').split('/').lastOrNull().orEmpty()
      if (p.isNotBlank()) return p
    }
    return this.trim().trim('/').ifBlank { error("Invalid room id/url: $this") }
  }
}

