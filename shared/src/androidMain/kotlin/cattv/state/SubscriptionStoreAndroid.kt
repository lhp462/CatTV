package cattv.state

import android.content.Context
import cattv.model.Streamer
import cattv.ui.player.VideoRenderMode
import cattv.ui.player.VideoSharpenMode
import cattv.ui.system.UiFormFactorMode
import cattv.util.AppLog
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

private val historyKeys = setOf("recently_watched", "search_history")

internal fun migrateLocalHistory(
  legacy: Map<String, *>,
  alreadyLocal: (String) -> Boolean,
  save: (Map<String, String>) -> Boolean,
  remove: (Set<String>) -> Boolean,
): Boolean {
  val keys = historyKeys.flatMap { listOf(it, "${it}_corrupt_backup") }.filter(legacy::containsKey).toSet()
  if (keys.isEmpty()) return true
  val missing = keys.filterNot(alreadyLocal).associateWith { legacy[it] as? String ?: return false }
  if (missing.isNotEmpty() && !save(missing)) return false
  return remove(keys)
}

class SubscriptionStoreAndroid(
  appContext: Context,
) : SubscriptionStore {
  private val prefs = appContext.getSharedPreferences("cattv_subscriptions", Context.MODE_PRIVATE)
  // Only cattv_subscriptions is allowlisted for backup and device transfer.
  private val history = appContext.getSharedPreferences("cattv_local_history", Context.MODE_PRIVATE)
  private fun storeFor(key: String) = if (key in historyKeys) history else prefs

  private val json = Json { ignoreUnknownKeys = true }
  // Synchronous in-memory cache preserving strict read-after-write consistency across rapid Activity recreation.
  private val listCache = ConcurrentHashMap<String, List<*>>()

  // Ordered single-lane IO writer: keeps JSON serialization completely off the UI thread while preserving write order.
  @OptIn(ExperimentalCoroutinesApi::class)
  private val ioWriterScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

  init {
    // Constructed on IO. Copy first, so interruption never deletes the only copy.
    if (historyKeys.any { prefs.contains(it) || prefs.contains("${it}_corrupt_backup") }) {
      val migrated = migrateLocalHistory(
        legacy = prefs.all,
        alreadyLocal = history::contains,
        save = { values ->
          val copy = history.edit()
          values.forEach { (key, value) -> copy.putString(key, value) }
          copy.commit()
        },
        remove = { keys ->
          val cleanup = prefs.edit()
          keys.forEach { cleanup.remove(it) }
          cleanup.commit()
        },
      )
      if (!migrated) AppLog.w(TAG, "History migration will retry next launch")
    }
    val currentSchema = prefs.getInt(KEY_SCHEMA_VERSION, 0)
    if (currentSchema < CURRENT_SCHEMA_VERSION) {
      prefs.edit().putInt(KEY_SCHEMA_VERSION, CURRENT_SCHEMA_VERSION).apply()
    }
  }

  private fun <T> decodeListOrEmpty(key: String, serializer: KSerializer<T>): List<T> {
    listCache[key]?.let { cached ->
      @Suppress("UNCHECKED_CAST")
      return cached as List<T>
    }
    val raw = storeFor(key).getString(key, null)?.takeIf { it.isNotBlank() }
    val decoded = if (raw == null) {
      emptyList()
    } else {
      runCatching { json.decodeFromString(ListSerializer(serializer), raw) }
        .getOrElse { err ->
          AppLog.e(TAG, "failed to decode $key; backing up corrupt JSON", err)
          runCatching {
            storeFor(key).edit().putString("${key}_corrupt_backup", raw).apply()
          }
          emptyList()
        }
    }
    val existing = listCache.putIfAbsent(key, decoded)
    @Suppress("UNCHECKED_CAST")
    return (existing ?: decoded) as List<T>
  }

  private fun <T> encodeListAsync(key: String, serializer: KSerializer<T>, items: List<T>) {
    val snapshot = items.toList()
    listCache[key] = snapshot
    ioWriterScope.launch {
      runCatching {
        val raw = json.encodeToString(ListSerializer(serializer), snapshot)
        val committed = storeFor(key).edit()
          .putString(key, raw)
          .remove("${key}_corrupt_backup")
          .commit()
        if (!committed) {
          AppLog.w(TAG, "SharedPreferences commit returned false for $key")
        }
      }.onFailure { err ->
        AppLog.e(TAG, "failed to encode/persist $key", err)
      }
    }
  }

  private fun loadFiniteFloat(key: String, default: Float, min: Float, max: Float): Float {
    val raw = runCatching { prefs.getFloat(key, default) }.getOrDefault(default)
    return if (raw.isFinite()) raw.coerceIn(min, max) else default
  }

  private fun saveFiniteFloat(key: String, value: Float, default: Float, min: Float, max: Float) {
    val safe = if (value.isFinite()) value.coerceIn(min, max) else default
    prefs.edit().putFloat(key, safe).apply()
  }

  override fun loadViewingPreferences(): ViewingPreferences =
    decodeListOrEmpty("viewing_preferences", ViewingPreferences.serializer()).firstOrNull() ?: ViewingPreferences()

  override fun saveViewingPreferences(value: ViewingPreferences) =
    encodeListAsync("viewing_preferences", ViewingPreferences.serializer(), listOf(value))

  override fun loadRecentlyWatched(): List<Streamer> =
    decodeListOrEmpty("recently_watched", Streamer.serializer())

  override fun saveRecentlyWatched(items: List<Streamer>) =
    encodeListAsync("recently_watched", Streamer.serializer(), items)

  override fun loadThemeMode(): ThemeMode {
    val raw = prefs.getString("theme_mode", null)?.trim().orEmpty()
    return runCatching { ThemeMode.valueOf(raw) }.getOrElse { ThemeMode.System }
  }

  override fun saveThemeMode(value: ThemeMode) {
    prefs.edit().putString("theme_mode", value.name).apply()
  }

  override fun loadUiFormFactorMode(): UiFormFactorMode {
    val raw = prefs.getString("ui_form_factor_mode", null)?.trim().orEmpty()
    return runCatching { UiFormFactorMode.valueOf(raw) }.getOrElse { UiFormFactorMode.Auto }
  }

  override fun saveUiFormFactorMode(value: UiFormFactorMode) {
    prefs.edit().putString("ui_form_factor_mode", value.name).apply()
  }

  override fun loadFollowedStreamers(): List<Streamer> =
    decodeListOrEmpty("followed_streamers", Streamer.serializer())

  override fun saveFollowedStreamers(items: List<Streamer>) {
    encodeListAsync("followed_streamers", Streamer.serializer(), items)
  }

  override fun loadPinnedFollowedStreamerKeys(): List<String> =
    decodeListOrEmpty("pinned_followed_streamer_keys", String.serializer())

  override fun savePinnedFollowedStreamerKeys(items: List<String>) {
    encodeListAsync("pinned_followed_streamer_keys", String.serializer(), items)
  }

  override fun saveFollowAndPinState(followed: List<Streamer>, pinnedKeys: List<String>) {
    val followedSnap = followed.toList()
    val pinnedSnap = pinnedKeys.toList()
    listCache["followed_streamers"] = followedSnap
    listCache["pinned_followed_streamer_keys"] = pinnedSnap
    ioWriterScope.launch {
      runCatching {
        val rawFollowed = json.encodeToString(ListSerializer(Streamer.serializer()), followedSnap)
        val rawPinned = json.encodeToString(ListSerializer(String.serializer()), pinnedSnap)
        val committed = prefs.edit()
          .putString("followed_streamers", rawFollowed)
          .putString("pinned_followed_streamer_keys", rawPinned)
          .remove("followed_streamers_corrupt_backup")
          .remove("pinned_followed_streamer_keys_corrupt_backup")
          .commit()
        if (!committed) {
          AppLog.w(TAG, "SharedPreferences commit returned false for follow+pin state")
        }
      }.onFailure { err ->
        AppLog.e(TAG, "failed to persist follow+pin state atomically", err)
      }
    }
  }

  override fun loadLandscapeDanmakuFontScale(): Float =
    loadFiniteFloat("landscape_danmaku_font_scale", default = 1.2f, min = 0.85f, max = 2.0f)

  override fun saveLandscapeDanmakuFontScale(value: Float) =
    saveFiniteFloat("landscape_danmaku_font_scale", value, default = 1.2f, min = 0.85f, max = 2.0f)

  override fun loadDanmakuFontScale(): Float =
    loadFiniteFloat("danmaku_font_scale", default = 1.0f, min = 0.85f, max = 1.3f)

  override fun saveDanmakuFontScale(value: Float) =
    saveFiniteFloat("danmaku_font_scale", value, default = 1.0f, min = 0.85f, max = 1.3f)

  override fun loadDanmakuOpacity(): Float =
    loadFiniteFloat("danmaku_opacity", default = 1.0f, min = 0.35f, max = 1.0f)

  override fun saveDanmakuOpacity(value: Float) =
    saveFiniteFloat("danmaku_opacity", value, default = 1.0f, min = 0.35f, max = 1.0f)

  override fun loadDanmakuAreaFraction(): Float =
    loadFiniteFloat("danmaku_area_fraction", default = 0.5f, min = 0.25f, max = 1.0f)

  override fun saveDanmakuAreaFraction(value: Float) =
    saveFiniteFloat("danmaku_area_fraction", value, default = 0.5f, min = 0.25f, max = 1.0f)

  override fun loadSubscribedPartitions(): List<SubscribedPartition> =
    decodeListOrEmpty("subscribed_partitions", SubscribedPartition.serializer())

  override fun saveSubscribedPartitions(items: List<SubscribedPartition>) {
    encodeListAsync("subscribed_partitions", SubscribedPartition.serializer(), items)
  }

  override fun loadDanmuBlockKeywords(): List<String> =
    decodeListOrEmpty("danmu_block_keywords", String.serializer())

  override fun saveDanmuBlockKeywords(items: List<String>) {
    encodeListAsync("danmu_block_keywords", String.serializer(), items)
  }

  override fun loadSimpleModeByPlatform(): List<SimpleModeEntry> =
    decodeListOrEmpty("simple_mode_by_platform", SimpleModeEntry.serializer())

  override fun saveSimpleModeByPlatform(items: List<SimpleModeEntry>) {
    encodeListAsync("simple_mode_by_platform", SimpleModeEntry.serializer(), items)
  }

  override fun loadSearchHistory(): List<String> =
    decodeListOrEmpty("search_history", String.serializer())

  override fun saveSearchHistory(items: List<String>) {
    encodeListAsync("search_history", String.serializer(), items)
  }

  override fun loadVideoSharpenMode(): VideoSharpenMode {
    val raw = prefs.getString("video_sharpen_mode", null)?.trim().orEmpty()
    if (raw.isEmpty()) return VideoSharpenMode.Off
    if (raw == "Sharp") return VideoSharpenMode.Fsr
    return runCatching { VideoSharpenMode.valueOf(raw) }.getOrElse { VideoSharpenMode.Off }
  }

  override fun saveVideoSharpenMode(value: VideoSharpenMode) {
    prefs.edit().putString("video_sharpen_mode", value.name).apply()
  }

  override fun loadVideoRenderMode(): VideoRenderMode {
    val raw = prefs.getString("video_render_mode", null)?.trim().orEmpty()
    return runCatching { VideoRenderMode.valueOf(raw) }.getOrElse { VideoRenderMode.Auto }
  }

  override fun saveVideoRenderMode(value: VideoRenderMode) {
    prefs.edit().putString("video_render_mode", value.name).apply()
  }

  override fun loadTvOverscanSafeArea(): Boolean = prefs.getBoolean("tv_overscan_safe_area", false)

  override fun saveTvOverscanSafeArea(value: Boolean) {
    prefs.edit().putBoolean("tv_overscan_safe_area", value).apply()
  }

  private companion object {
    const val TAG = "CatTV-Prefs"
    const val KEY_SCHEMA_VERSION = "prefs_schema_version"
    const val CURRENT_SCHEMA_VERSION = 1
  }
}
