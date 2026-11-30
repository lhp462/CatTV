package cattv.platform.huya

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URI
import java.nio.charset.Charset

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

  suspend fun fetchWsInfo(client: OkHttpClient, roomIdOrUrl: String): HuyaWsInfo {
    val rid = roomIdOrUrl.toRoomId()
    val page = fetchText(
      client,
      "https://www.huya.com/$rid",
      headers = mapOf(
        "User-Agent" to genUa(),
        "Referer" to "https://www.huya.com/",
      ),
    )

    val ayyuid = resolveAyyuid(client, rid, page)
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
    if (len <= 0 || start < 0 || start + len > data.size) return null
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
    return try {
      val ios = Tars.Input(data, 0, data.size)
      val top = ios.readInt32(0, required = false, defaultValue = -1)
      if (top != 7 && top != 22) return emptyList()

      val b1Range = ios.readSimpleBytesSliceRange(1)
      if (b1Range < 0L) return emptyList()
      val b1Start = (b1Range ushr 32).toInt()
      val b1Len = b1Range.toInt()
      if (b1Len <= 0) return emptyList()

      val inner = Tars.Input(data, b1Start, b1Start + b1Len)
      if (top == 7) {
        val nested = inner.readInt64(1, required = false, defaultValue = -1L)
        if (nested != 1400L) return emptyList()
        val b2Range = inner.readSimpleBytesSliceRange(2)
        if (b2Range < 0L) return emptyList()
        val decoded = decodeMessageNotice(data, (b2Range ushr 32).toInt(), b2Range.toInt())
        if (decoded != null) listOf(decoded) else emptyList()
      } else {
        // top == 22: WSPushMessage_V2 { 0: sGroupId (string), 1: vMsgItem (list<WSMsgItem>) }
        val out = ArrayList<HuyaChatDecoded>()
        inner.readStructList(1) { item ->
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
    } catch (_: Throwable) {
      emptyList()
    }
  }

  fun peekCmds(data: ByteArray): Pair<Int?, Int?> {
    val ios = Tars.Input(data, 0, data.size)
    val top = ios.readInt32(0, required = false, defaultValue = -1)
    if (top == 22) return top to 22
    val b1Range = ios.readSimpleBytesSliceRange(1)
    val nested = if (b1Range > 0L) {
      val s = (b1Range ushr 32).toInt()
      val inner = Tars.Input(data, s, s + b1Range.toInt())
      runCatching { inner.readInt64(1, required = false, defaultValue = -1L).toInt() }.getOrNull()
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

  private suspend fun resolveAyyuid(client: OkHttpClient, rid: String, page: String): String {
    Regex("""var\s+TT_PROFILE_INFO\s*=\s*(\{[\s\S]*?\});""")
      .find(page)
      ?.groupValues
      ?.getOrNull(1)
      ?.let { raw ->
        runCatching {
          val j = json.parseToJsonElement(raw)
          (j as? JsonObject)?.get("lp")?.asString()?.takeIf { it.isNotBlank() }
        }.getOrNull()
      }
      ?.let { return it }

    Regex("""\\\"lp\\\"\s*:\s*\\\"?(\d+)\\\"?""")
      .find(page)
      ?.groupValues
      ?.getOrNull(1)
      ?.takeIf { it.isNotBlank() }
      ?.let { return it }

    Regex("""\\\"ayyuid\\\"\s*:\s*\\\"?(\d+)\\\"?""").find(page)?.groupValues?.getOrNull(1)?.let { return it }
    Regex("""\\\"yyuid\\\"\s*:\s*\\\"?(\d+)\\\"?""").find(page)?.groupValues?.getOrNull(1)?.let { return it }

    val api = "https://mp.huya.com/cache.php?m=Live&do=profileRoom&roomid=$rid"
    val body = fetchText(client, api, headers = mapOf("User-Agent" to genUa()))
    runCatching {
      val j = json.parseToJsonElement(body)
      findUidInJson(j)
    }.getOrNull()?.let { return it }

    return rid
  }

  private fun findUidInJson(v: JsonElement): String? {
    return when (v) {
      is JsonObject -> {
        for ((k, value) in v) {
          val key = k.lowercase()
          if (key == "ayyuid" || key == "yyuid" || key == "lp" || key == "uid") {
            value.asString()?.takeIf { it.isNotBlank() }?.let { return it }
          }
          findUidInJson(value)?.let { return it }
        }
        null
      }
      is JsonArray -> v.firstNotNullOfOrNull { findUidInJson(it) }
      else -> null
    }
  }

  private fun JsonElement.asString(): String? = when (this) {
    is JsonPrimitive -> if (isString) content else content
    else -> null
  }

  private fun genUa(): String =
    "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

  private suspend fun fetchText(client: OkHttpClient, url: String, headers: Map<String, String> = emptyMap()): String {
    return withContext(Dispatchers.IO) {
      val reqBuilder = Request.Builder().url(url)
      headers.forEach { (k, v) -> reqBuilder.header(k, v) }
      client.newCall(reqBuilder.build()).execute().use { resp ->
        if (!resp.isSuccessful) error("HTTP ${resp.code} for $url")
        resp.body?.string() ?: ""
      }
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

