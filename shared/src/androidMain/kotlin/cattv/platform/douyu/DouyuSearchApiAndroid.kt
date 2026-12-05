package cattv.platform.douyu

import cattv.model.Platform
import cattv.model.Streamer
import cattv.util.asJsonObjectOrNull
import cattv.util.asLongOrNull
import cattv.util.asStringOrNull
import cattv.util.normalizeHttpUrl
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.headers
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import java.security.MessageDigest
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement

class DouyuSearchApiAndroid(
  private val client: HttpClient,
) {
  private val json = Json { ignoreUnknownKeys = true; isLenient = true }

  private fun md5Hex(input: String): String {
    val bytes = MessageDigest.getInstance("MD5").digest(input.toByteArray())
    return bytes.joinToString("") { b -> "%02x".format(b) }
  }

  private fun findList(data: JsonElement?): JsonArray? {
    if (data is JsonArray) return data
    val obj = data.asJsonObjectOrNull() ?: return null
    val candidates = listOf(
      "relateUser",
      "relate_user",
      "relate",
      "relateUserList",
      "relate_user_list",
    )
    candidates.forEach { key ->
      val el = obj[key]
      if (el is JsonArray) return el
    }
    return null
  }

  suspend fun searchAnchors(keyword: String): List<Streamer> = withContext(Dispatchers.IO) {
    val trimmed = keyword.trim()
    if (trimmed.isEmpty()) return@withContext emptyList()

    val didSeed = "${System.nanoTime()}-${Random.nextInt()}"
    val did = md5Hex(didSeed)

    val httpResp = client.get("https://www.douyu.com/japi/search/api/searchUser") {
      parameter("kw", trimmed)
      parameter("page", "1")
      parameter("pageSize", "20")
      parameter("filterType", "0")
      headers {
        append("Referer", "https://www.douyu.com/search/")
        append("Cookie", "dy_did=$did; acf_did=$did")
      }
    }
    if (!httpResp.status.isSuccess()) return@withContext emptyList()
    val text = httpResp.bodyAsText()

    val root = runCatching { json.parseToJsonElement(text).asJsonObjectOrNull() }.getOrNull() ?: return@withContext emptyList()
    val list = findList(root["data"]) ?: return@withContext emptyList()

    fun lastPathSegment(url: String): String {
      val t = url.trim().trimEnd('/')
      return t.substringAfterLast('/', missingDelimiterValue = t)
    }

    list.mapNotNull { el ->
      val itemObj = el.asJsonObjectOrNull() ?: return@mapNotNull null

      val type = itemObj["type"].asLongOrNull()
      if (type != null && type != 1L) return@mapNotNull null

      val anchorObj = itemObj["anchorInfo"].asJsonObjectOrNull() ?: itemObj

      val roomId =
        anchorObj["rid"].asStringOrNull()
          ?: anchorObj["room_id"].asStringOrNull()
          ?: anchorObj["roomId"].asStringOrNull()
          ?: anchorObj["rid"].asLongOrNull()?.toString()
          ?: anchorObj["room_id"].asLongOrNull()?.toString()
          ?: anchorObj["roomId"].asLongOrNull()?.toString()
          ?: anchorObj["bkUrl"].asStringOrNull()?.let(::lastPathSegment)
          ?: ""
      if (roomId.isBlank()) return@mapNotNull null

      val name =
        anchorObj["nickName"].asStringOrNull()
          ?: anchorObj["nickname"].asStringOrNull()
          ?: anchorObj["user_name"].asStringOrNull()
          ?: anchorObj["userName"].asStringOrNull()
          ?: ""
      if (name.isBlank()) return@mapNotNull null

      val title =
        anchorObj["roomName"].asStringOrNull()
          ?: anchorObj["room_name"].asStringOrNull()
          ?: anchorObj["description"].asStringOrNull()
          ?: anchorObj["title"].asStringOrNull()
          ?: "暂无标题"

      val avatar =
        anchorObj["avatar"].asStringOrNull()
          ?: anchorObj["avatar_url"].asStringOrNull()
          ?: anchorObj["avatarUrl"].asStringOrNull()

      val isLive = anchorObj["isLive"].asLongOrNull() ?: anchorObj["is_live"].asLongOrNull()
      val isLoop = anchorObj["isLoop"].asLongOrNull() ?: anchorObj["is_loop"].asLongOrNull()
      val videoLoop = anchorObj["videoLoop"].asLongOrNull() ?: anchorObj["video_loop"].asLongOrNull()
      val liveStatus = when (isLive) {
        1L -> true
        2L -> false
        else -> (isLoop != 1L) && (videoLoop != 1L)
      }

      Streamer(
        platform = Platform.Douyu,
        roomId = roomId,
        name = name,
        title = title.ifBlank { "暂无标题" },
        viewerText = "",
        avatarUrl = normalizeHttpUrl(avatar),
        coverUrl = null,
        isLive = liveStatus,
      )
    }
  }
}
