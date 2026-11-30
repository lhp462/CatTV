package cattv.state

import android.content.Context
import cattv.model.Streamer
import cattv.ui.player.VideoRenderMode
import cattv.ui.player.VideoSharpenMode
import cattv.ui.system.UiFormFactorMode
import cattv.util.AppLog
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

class SubscriptionStoreAndroid(
  appContext: Context,
) : SubscriptionStore {
  private val prefs = appContext.getSharedPreferences("cattv_subscriptions", Context.MODE_PRIVATE)
  private val json = Json { ignoreUnknownKeys = true }

  private fun <T> decodeListOrEmpty(key: String, serializer: KSerializer<T>): List<T> {
    val raw = prefs.getString(key, null)?.takeIf { it.isNotBlank() } ?: return emptyList()
    return runCatching { json.decodeFromString(ListSerializer(serializer), raw) }
      .getOrElse { err ->
        AppLog.e(TAG, "failed to decode $key; backing up corrupt JSON", err)
        runCatching {
          prefs.edit().putString("${key}_corrupt_backup", raw).apply()
        }
        emptyList()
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
    val raw = json.encodeToString(ListSerializer(Streamer.serializer()), items)
    prefs.edit().putString("followed_streamers", raw).apply()
  }

  override fun loadPinnedFollowedStreamerKeys(): List<String> =
    decodeListOrEmpty("pinned_followed_streamer_keys", String.serializer())

  override fun savePinnedFollowedStreamerKeys(items: List<String>) {
    val raw = json.encodeToString(ListSerializer(String.serializer()), items)
    prefs.edit().putString("pinned_followed_streamer_keys", raw).apply()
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
    val raw = json.encodeToString(ListSerializer(SubscribedPartition.serializer()), items)
    prefs.edit().putString("subscribed_partitions", raw).apply()
  }

  override fun loadDanmuBlockKeywords(): List<String> =
    decodeListOrEmpty("danmu_block_keywords", String.serializer())

  override fun saveDanmuBlockKeywords(items: List<String>) {
    val raw = json.encodeToString(ListSerializer(String.serializer()), items)
    prefs.edit().putString("danmu_block_keywords", raw).apply()
  }

  override fun loadSimpleModeByPlatform(): List<SimpleModeEntry> =
    decodeListOrEmpty("simple_mode_by_platform", SimpleModeEntry.serializer())

  override fun saveSimpleModeByPlatform(items: List<SimpleModeEntry>) {
    val raw = json.encodeToString(ListSerializer(SimpleModeEntry.serializer()), items)
    prefs.edit().putString("simple_mode_by_platform", raw).apply()
  }

  override fun loadSearchHistory(): List<String> =
    decodeListOrEmpty("search_history", String.serializer())

  override fun saveSearchHistory(items: List<String>) {
    val raw = json.encodeToString(ListSerializer(String.serializer()), items)
    prefs.edit().putString("search_history", raw).apply()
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
  }
}
