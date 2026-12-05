package cattv.platform.bilibili

import android.os.SystemClock
import cattv.util.asJsonObjectOrNull
import cattv.util.asLongOrNull
import cattv.util.asStringOrNull
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.headers
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import java.security.MessageDigest
import kotlin.math.min
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

data class BilibiliNavInfo(
  val imgKey: String,
  val subKey: String,
  val mixinKey: String,
  val mid: Long?,
)

/**
 * Shared thread-safe WBI signer & `/x/web-interface/nav` cache used by both
 * [BilibiliLiveListApiAndroid] and [BilibiliDanmakuClientAndroid].
 */
class BilibiliWbiSigner(
  private val client: HttpClient,
) {
  companion object {
    private const val NAV_CACHE_TTL_MS = 6 * 60 * 60 * 1000L
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val MIXIN_KEY_ENC_TAB = intArrayOf(
      46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35,
      27, 43, 5, 49, 33, 9, 42, 19, 29, 28, 14, 39, 12, 38, 41, 13,
      37, 48, 7, 16, 24, 55, 40, 61, 26, 17, 0, 1, 60, 51, 30, 4,
      22, 25, 54, 21, 56, 59, 6, 63, 57, 62, 11, 36, 20, 34, 44, 52,
    )

    fun getMixinKey(orig: String): String {
      val bytes = orig.encodeToByteArray()
      val take = min(32, MIXIN_KEY_ENC_TAB.size)
      val sb = StringBuilder(32)
      for (i in 0 until take) {
        val idx = MIXIN_KEY_ENC_TAB[i]
        val b = bytes.getOrNull(idx) ?: 0
        sb.append((b.toInt() and 0xFF).toChar())
      }
      return sb.toString()
    }

    private val HEX_UPPER = charArrayOf(
      '0', '1', '2', '3', '4', '5', '6', '7',
      '8', '9', 'A', 'B', 'C', 'D', 'E', 'F',
    )

    fun urlEncodedWbiComponent(input: String): String {
      val filtered = buildString(input.length) {
        for (ch in input) {
          if (ch != '!' && ch != '\'' && ch != '(' && ch != ')' && ch != '*') {
            append(ch)
          }
        }
      }
      val bytes = filtered.encodeToByteArray()
      val out = StringBuilder(bytes.size + 16)
      for (rawByte in bytes) {
        val b = rawByte.toInt() and 0xFF
        val isUnreserved = (b in 'a'.code..'z'.code) ||
          (b in 'A'.code..'Z'.code) ||
          (b in '0'.code..'9'.code) ||
          b == '-'.code || b == '_'.code || b == '.'.code || b == '~'.code
        if (isUnreserved) {
          out.append(b.toChar())
        } else {
          out.append('%')
          out.append(HEX_UPPER[b ushr 4])
          out.append(HEX_UPPER[b and 0x0F])
        }
      }
      return out.toString()
    }

    fun md5Hex(input: String): String {
      val bytes = MessageDigest.getInstance("MD5").digest(input.encodeToByteArray())
      val sb = StringBuilder(bytes.size * 2)
      for (b in bytes) sb.append(String.format("%02x", b))
      return sb.toString()
    }

    private fun takeFilename(url: String): String? {
      val slash = url.lastIndexOf('/')
      if (slash < 0) return null
      val tail = url.substring(slash + 1)
      val dot = tail.lastIndexOf('.')
      if (dot <= 0) return null
      return tail.substring(0, dot)
    }
  }

  private data class CachedNavEntry(
    val nav: BilibiliNavInfo,
    val cookieSnapshot: String,
    val cachedAtElapsedMs: Long,
  )

  private val navMutex = Mutex()
  @Volatile private var cachedNav: CachedNavEntry? = null

  fun invalidate() {
    cachedNav = null
  }

  suspend fun getNavInfo(cookie: String = "", forceRefresh: Boolean = false): BilibiliNavInfo = withContext(Dispatchers.IO) {
    val normalizedCookie = cookie.trim()
    val now = SystemClock.elapsedRealtime()
    if (!forceRefresh) {
      cachedNav?.takeIf {
        it.cookieSnapshot == normalizedCookie && now - it.cachedAtElapsedMs < NAV_CACHE_TTL_MS
      }?.let { return@withContext it.nav }
    }

    navMutex.withLock {
      val nowLocked = SystemClock.elapsedRealtime()
      if (!forceRefresh) {
        cachedNav?.takeIf {
          it.cookieSnapshot == normalizedCookie && nowLocked - it.cachedAtElapsedMs < NAV_CACHE_TTL_MS
        }?.let { return@withLock it.nav }
      }

      val resp = client.get("https://api.bilibili.com/x/web-interface/nav") {
        headers {
          set("User-Agent", "Mozilla/5.0 (X11; Linux x86_64; rv:138.0) Gecko/20100101 Firefox/138.0")
          set("Referer", "https://www.bilibili.com/")
          if (normalizedCookie.isNotEmpty()) set("Cookie", normalizedCookie)
        }
      }
      if (!resp.status.isSuccess()) error("B站 nav 请求失败: HTTP ${resp.status.value}")
      val text = resp.bodyAsText()
      val root = json.parseToJsonElement(text).asJsonObjectOrNull() ?: error("B站 nav 响应格式错误")
      val data = root["data"].asJsonObjectOrNull() ?: error("B站 nav data 为空")
      val mid = data["mid"].asLongOrNull()
      val wbi = data["wbi_img"].asJsonObjectOrNull() ?: error("B站 nav wbi_img 为空")
      val imgUrl = wbi["img_url"].asStringOrNull()?.trim().orEmpty()
      val subUrl = wbi["sub_url"].asStringOrNull()?.trim().orEmpty()
      val imgKey = takeFilename(imgUrl) ?: error("B站 img_key 解析失败")
      val subKey = takeFilename(subUrl) ?: error("B站 sub_key 解析失败")
      val nav = BilibiliNavInfo(
        imgKey = imgKey,
        subKey = subKey,
        mixinKey = getMixinKey(imgKey + subKey),
        mid = mid,
      )
      cachedNav = CachedNavEntry(
        nav = nav,
        cookieSnapshot = normalizedCookie,
        cachedAtElapsedMs = SystemClock.elapsedRealtime(),
      )
      nav
    }
  }

  suspend fun signQuery(
    params: List<Pair<String, String>>,
    cookie: String = "",
    forceRefresh: Boolean = false,
  ): Pair<String, Long?> {
    val nav = getNavInfo(cookie = cookie, forceRefresh = forceRefresh)
    val wts = (System.currentTimeMillis() / 1000L).toString()
    val all = (params + ("wts" to wts)).sortedBy { it.first }
    val query = all.joinToString("&") { (k, v) ->
      "${urlEncodedWbiComponent(k)}=${urlEncodedWbiComponent(v)}"
    }
    val wRid = md5Hex(query + nav.mixinKey)
    return "$query&w_rid=$wRid" to nav.mid
  }
}
