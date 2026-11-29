package cattv.state

import android.content.Context
import cattv.model.Streamer
import cattv.ui.player.VideoRenderMode
import cattv.ui.player.VideoSharpenMode
import cattv.ui.system.UiFormFactorMode
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

class SubscriptionStoreAndroid(
  appContext: Context,
) : SubscriptionStore {
  private val prefs = appContext.getSharedPreferences("cattv_subscriptions", Context.MODE_PRIVATE)
  private val json = Json { ignoreUnknownKeys = true }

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

  override fun loadFollowedStreamers(): List<Streamer> {
    val raw = prefs.getString("followed_streamers", null)?.takeIf { it.isNotBlank() } ?: return emptyList()
    return runCatching { json.decodeFromString(ListSerializer(Streamer.serializer()), raw) }.getOrElse { emptyList() }
  }

  override fun saveFollowedStreamers(items: List<Streamer>) {
    val raw = json.encodeToString(ListSerializer(Streamer.serializer()), items)
    prefs.edit().putString("followed_streamers", raw).apply()
  }

  override fun loadPinnedFollowedStreamerKeys(): List<String> {
    val raw = prefs.getString("pinned_followed_streamer_keys", null)?.takeIf { it.isNotBlank() } ?: return emptyList()
    return runCatching { json.decodeFromString(ListSerializer(String.serializer()), raw) }.getOrElse { emptyList() }
  }

  override fun savePinnedFollowedStreamerKeys(items: List<String>) {
    val raw = json.encodeToString(ListSerializer(String.serializer()), items)
    prefs.edit().putString("pinned_followed_streamer_keys", raw).apply()
  }

  override fun loadLandscapeDanmakuFontScale(): Float {
    val raw = prefs.getFloat("landscape_danmaku_font_scale", 1.2f)
    return raw.coerceIn(0.85f, 2.0f)
  }

  override fun saveLandscapeDanmakuFontScale(value: Float) {
    prefs.edit().putFloat("landscape_danmaku_font_scale", value.coerceIn(0.85f, 2.0f)).apply()
  }

  override fun loadDanmakuFontScale(): Float {
    val raw = prefs.getFloat("danmaku_font_scale", 1.0f)
    return raw.coerceIn(0.85f, 1.3f)
  }

  override fun saveDanmakuFontScale(value: Float) {
    prefs.edit().putFloat("danmaku_font_scale", value.coerceIn(0.85f, 1.3f)).apply()
  }

  override fun loadDanmakuOpacity(): Float {
    val raw = prefs.getFloat("danmaku_opacity", 1.0f)
    return raw.coerceIn(0.35f, 1.0f)
  }

  override fun saveDanmakuOpacity(value: Float) {
    prefs.edit().putFloat("danmaku_opacity", value.coerceIn(0.35f, 1.0f)).apply()
  }

  override fun loadDanmakuAreaFraction(): Float {
    val raw = prefs.getFloat("danmaku_area_fraction", 0.5f)
    return raw.coerceIn(0.25f, 1.0f)
  }

  override fun saveDanmakuAreaFraction(value: Float) {
    prefs.edit().putFloat("danmaku_area_fraction", value.coerceIn(0.25f, 1.0f)).apply()
  }

  override fun loadSubscribedPartitions(): List<SubscribedPartition> {
    val raw = prefs.getString("subscribed_partitions", null)?.takeIf { it.isNotBlank() } ?: return emptyList()
    return runCatching { json.decodeFromString(ListSerializer(SubscribedPartition.serializer()), raw) }.getOrElse { emptyList() }
  }

  override fun saveSubscribedPartitions(items: List<SubscribedPartition>) {
    val raw = json.encodeToString(ListSerializer(SubscribedPartition.serializer()), items)
    prefs.edit().putString("subscribed_partitions", raw).apply()
  }

  override fun loadDanmuBlockKeywords(): List<String> {
    val raw = prefs.getString("danmu_block_keywords", null)?.takeIf { it.isNotBlank() } ?: return emptyList()
    return runCatching { json.decodeFromString(ListSerializer(String.serializer()), raw) }.getOrElse { emptyList() }
  }

  override fun saveDanmuBlockKeywords(items: List<String>) {
    val raw = json.encodeToString(ListSerializer(String.serializer()), items)
    prefs.edit().putString("danmu_block_keywords", raw).apply()
  }

  override fun loadSimpleModeByPlatform(): List<SimpleModeEntry> {
    val raw = prefs.getString("simple_mode_by_platform", null)?.takeIf { it.isNotBlank() } ?: return emptyList()
    return runCatching { json.decodeFromString(ListSerializer(SimpleModeEntry.serializer()), raw) }.getOrElse { emptyList() }
  }

  override fun saveSimpleModeByPlatform(items: List<SimpleModeEntry>) {
    val raw = json.encodeToString(ListSerializer(SimpleModeEntry.serializer()), items)
    prefs.edit().putString("simple_mode_by_platform", raw).apply()
  }

  override fun loadSearchHistory(): List<String> {
    val raw = prefs.getString("search_history", null)?.takeIf { it.isNotBlank() } ?: return emptyList()
    return runCatching { json.decodeFromString(ListSerializer(String.serializer()), raw) }.getOrElse { emptyList() }
  }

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

  override fun loadPreferHevc(): Boolean = prefs.getBoolean("prefer_hevc", true)

  override fun savePreferHevc(value: Boolean) {
    prefs.edit().putBoolean("prefer_hevc", value).apply()
  }

  override fun loadTunneledPlayback(): Boolean = prefs.getBoolean("tunneled_playback", false)

  override fun saveTunneledPlayback(value: Boolean) {
    prefs.edit().putBoolean("tunneled_playback", value).apply()
  }
}
