package cattv.state

import cattv.model.Platform
import cattv.model.Streamer
import cattv.ui.player.VideoRenderMode
import cattv.ui.player.VideoSharpenMode
import cattv.ui.system.UiFormFactorMode
import kotlinx.serialization.Serializable

@Serializable
data class SimpleModeEntry(
  val platform: Platform,
  val enabled: Boolean,
)

interface SubscriptionStore {
  fun loadViewingPreferences() = ViewingPreferences()
  fun saveViewingPreferences(value: ViewingPreferences) {}
  fun loadRecentlyWatched(): List<Streamer> = emptyList()
  fun saveRecentlyWatched(items: List<Streamer>) {}

  fun loadThemeMode(): ThemeMode
  fun saveThemeMode(value: ThemeMode)

  fun loadUiFormFactorMode(): UiFormFactorMode = UiFormFactorMode.Auto
  fun saveUiFormFactorMode(value: UiFormFactorMode) {}

  fun loadFollowedStreamers(): List<Streamer>
  fun saveFollowedStreamers(items: List<Streamer>)

  fun loadPinnedFollowedStreamerKeys(): List<String>
  fun savePinnedFollowedStreamerKeys(items: List<String>)

  fun saveFollowAndPinState(followed: List<Streamer>, pinnedKeys: List<String>) {
    saveFollowedStreamers(followed)
    savePinnedFollowedStreamerKeys(pinnedKeys)
  }

  fun loadLandscapeDanmakuFontScale(): Float
  fun saveLandscapeDanmakuFontScale(value: Float)

  fun loadDanmakuFontScale(): Float
  fun saveDanmakuFontScale(value: Float)

  fun loadDanmakuOpacity(): Float
  fun saveDanmakuOpacity(value: Float)

  fun loadDanmakuAreaFraction(): Float
  fun saveDanmakuAreaFraction(value: Float)

  fun loadSubscribedPartitions(): List<SubscribedPartition>
  fun saveSubscribedPartitions(items: List<SubscribedPartition>)

  fun loadDanmuBlockKeywords(): List<String>
  fun saveDanmuBlockKeywords(items: List<String>)

  fun loadSimpleModeByPlatform(): List<SimpleModeEntry>
  fun saveSimpleModeByPlatform(items: List<SimpleModeEntry>)

  fun loadSearchHistory(): List<String> = emptyList()
  fun saveSearchHistory(items: List<String>) {}

  fun loadVideoSharpenMode(): VideoSharpenMode = VideoSharpenMode.Off
  fun saveVideoSharpenMode(value: VideoSharpenMode) {}

  fun loadVideoRenderMode(): VideoRenderMode = VideoRenderMode.Auto
  fun saveVideoRenderMode(value: VideoRenderMode) {}

  fun loadTvOverscanSafeArea(): Boolean = false
  fun saveTvOverscanSafeArea(value: Boolean) {}
}

object InMemorySubscriptionStore : SubscriptionStore {
  private var themeMode: ThemeMode = ThemeMode.System
  private var uiFormFactorMode: UiFormFactorMode = UiFormFactorMode.Auto
  private var followed: List<Streamer> = emptyList()
  private var pinnedKeys: List<String> = emptyList()
  private var landscapeDanmakuFontScale: Float = 1.2f
  private var danmakuFontScale: Float = 1.0f
  private var danmakuOpacity: Float = 1.0f
  private var danmakuAreaFraction: Float = 0.5f
  private var partitions: List<SubscribedPartition> = emptyList()
  private var danmuBlockKeywords: List<String> = emptyList()
  private var simpleModes: List<SimpleModeEntry> = emptyList()
  private var searchHistory: List<String> = emptyList()
  private var videoSharpenMode: VideoSharpenMode = VideoSharpenMode.Off
  private var videoRenderMode: VideoRenderMode = VideoRenderMode.Auto
  private var tvOverscanSafeArea: Boolean = false

  override fun loadThemeMode(): ThemeMode = themeMode

  override fun saveThemeMode(value: ThemeMode) {
    themeMode = value
  }

  override fun loadUiFormFactorMode(): UiFormFactorMode = uiFormFactorMode

  override fun saveUiFormFactorMode(value: UiFormFactorMode) {
    uiFormFactorMode = value
  }

  override fun loadFollowedStreamers(): List<Streamer> = followed

  override fun saveFollowedStreamers(items: List<Streamer>) {
    followed = items.toList()
  }

  override fun loadPinnedFollowedStreamerKeys(): List<String> = pinnedKeys

  override fun savePinnedFollowedStreamerKeys(items: List<String>) {
    pinnedKeys = items.toList()
  }

  override fun saveFollowAndPinState(followed: List<Streamer>, pinnedKeys: List<String>) {
    this.followed = followed.toList()
    this.pinnedKeys = pinnedKeys.toList()
  }

  override fun loadLandscapeDanmakuFontScale(): Float = landscapeDanmakuFontScale

  override fun saveLandscapeDanmakuFontScale(value: Float) {
    landscapeDanmakuFontScale = value
  }

  override fun loadDanmakuFontScale(): Float = danmakuFontScale

  override fun saveDanmakuFontScale(value: Float) {
    danmakuFontScale = value
  }

  override fun loadDanmakuOpacity(): Float = danmakuOpacity

  override fun saveDanmakuOpacity(value: Float) {
    danmakuOpacity = value
  }

  override fun loadDanmakuAreaFraction(): Float = danmakuAreaFraction

  override fun saveDanmakuAreaFraction(value: Float) {
    danmakuAreaFraction = value
  }

  override fun loadSubscribedPartitions(): List<SubscribedPartition> = partitions

  override fun saveSubscribedPartitions(items: List<SubscribedPartition>) {
    partitions = items.toList()
  }

  override fun loadDanmuBlockKeywords(): List<String> = danmuBlockKeywords

  override fun saveDanmuBlockKeywords(items: List<String>) {
    danmuBlockKeywords = items.toList()
  }

  override fun loadSimpleModeByPlatform(): List<SimpleModeEntry> = simpleModes

  override fun saveSimpleModeByPlatform(items: List<SimpleModeEntry>) {
    simpleModes = items.toList()
  }

  override fun loadSearchHistory(): List<String> = searchHistory

  override fun saveSearchHistory(items: List<String>) {
    searchHistory = items.toList()
  }

  override fun loadVideoSharpenMode(): VideoSharpenMode = videoSharpenMode

  override fun saveVideoSharpenMode(value: VideoSharpenMode) {
    videoSharpenMode = value
  }

  override fun loadVideoRenderMode(): VideoRenderMode = videoRenderMode

  override fun saveVideoRenderMode(value: VideoRenderMode) {
    videoRenderMode = value
  }

  override fun loadTvOverscanSafeArea(): Boolean = tvOverscanSafeArea

  override fun saveTvOverscanSafeArea(value: Boolean) {
    tvOverscanSafeArea = value
  }
}
