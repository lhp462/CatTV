package cattv.ui.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier

enum class VideoScaleMode(val label: String) {
  Fit("适应屏幕"),
  CropZoom("铺满裁剪"),
  Stretch("全屏拉伸"),
}

enum class VideoSharpenMode(
  val label: String,
  val shaderModeId: Int,
  val sharpness: Float,
) {
  Off("关", 0, 0.0f),
  Deband("去色带", 1, 0.20f),
  Standard("标准锐化", 2, 0.48f),
  Fsr("FSR超分", 3, 0.78f),
}

@Immutable
data class StreamPlaybackStats(
  val width: Int = 0,
  val height: Int = 0,
  val fps: Int = 0,
  val codec: String = "",
  val bitrateKbps: Int = 0,
  val tunneled: Boolean = false,
) {
  val bitrateLabel: String
    get() = when {
      bitrateKbps >= 1000 -> {
        val tenths = (bitrateKbps + 50) / 100
        "${tenths / 10}.${tenths % 10}Mbps"
      }
      bitrateKbps > 0 -> "${bitrateKbps}Kbps"
      else -> ""
    }

  val summaryLabel: String
    get() = buildList {
      if (width > 0 && height > 0) add("${width}×${height}")
      if (fps >= 20) add("${fps}fps")
      if (bitrateLabel.isNotBlank()) add(bitrateLabel)
      if (codec.isNotBlank()) add(codec)
    }.joinToString(" · ")
}

@Composable
expect fun StreamPlayer(
  url: String,
  fullscreen: Boolean = false,
  liveMode: Boolean = true,
  scaleMode: VideoScaleMode = VideoScaleMode.Fit,
  sharpenMode: VideoSharpenMode = VideoSharpenMode.Off,
  tunneledPlayback: Boolean = false,
  reloadNonce: Int = 0,
  codecResetGeneration: Int = 0,
  proactiveRenewIntervalMs: Long = 0L,
  refreshStreamUrl: (suspend (rotateLine: Boolean) -> String?)? = null,
  onBufferingChanged: (Boolean) -> Unit = {},
  onVideoAspectRatioChanged: (Float?) -> Unit = {},
  onPlaybackStatsChanged: (StreamPlaybackStats) -> Unit = {},
  onSharpenAutoDisabled: () -> Unit = {},
  onStallDetected: (String) -> Unit = {},
  onHealthyPlayback: () -> Unit = {},
  onError: (String) -> Unit = {},
  modifier: Modifier = Modifier,
)
