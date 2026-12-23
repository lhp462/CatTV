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
  Fsr("FSR锐化", 3, 0.85f),
}

enum class VideoRenderMode(
  val label: String,
  val shortDesc: String,
) {
  Auto("智能适配", "按设备形态与解码器能力自动选择：电视防过曝，盒端/移动端零拷贝直出，异常自动回退软解"),
  ColorSafe("色彩防过曝", "GPU 标准 sRGB 合成，抑制部分智能电视直通图层过曝发白"),
  SurfaceDirect("硬件直出", "SurfaceView 零拷贝直通，兼顾 60fps 流畅度、低功耗与原生 HDR"),
  SoftwareSafe("兼容软解", "系统软解 + H.264 兼容流，解决异常硬件解码器绿屏、花屏或黑屏"),
}

@Immutable
data class StreamPlaybackStats(
  val width: Int = 0,
  val height: Int = 0,
  val fps: Int = 0,
  val codec: String = "",
  val bitrateKbps: Int = 0,
  val droppedFrames: Int = 0,
  val recentDroppedFrames: Int = 0,
  val bufferedMs: Long = 0,
  val sharpenMode: VideoSharpenMode = VideoSharpenMode.Off,
  val decoderName: String = "",
  val colorSafeActive: Boolean = false,
  val softwareDecodeActive: Boolean = false,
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
      if (softwareDecodeActive) add("软解")
    }.joinToString(" · ")
}

@Composable
expect fun StreamPlayer(
  url: String,
  fullscreen: Boolean = false,
  liveMode: Boolean = true,
  scaleMode: VideoScaleMode = VideoScaleMode.Fit,
  sharpenMode: VideoSharpenMode = VideoSharpenMode.Off,
  renderMode: VideoRenderMode = VideoRenderMode.Auto,
  forceSoftwareDecode: Boolean = false,
  reloadNonce: Int = 0,
  codecResetGeneration: Int = 0,
  proactiveRenewIntervalMs: Long = 0L,
  refreshStreamUrl: (suspend (rotateLine: Boolean) -> String?)? = null,
  onFirstFrame: () -> Unit = {},
  onBufferingChanged: (Boolean) -> Unit = {},
  onVideoAspectRatioChanged: (Float?) -> Unit = {},
  onPlaybackStatsChanged: (StreamPlaybackStats) -> Unit = {},
  onSharpenAutoDowngraded: (VideoSharpenMode) -> Unit = {},
  onSharpenAutoDisabled: () -> Unit = {},
  onHardwareVideoDecoderFailed: () -> Unit = {},
  onStallDetected: (String) -> Unit = {},
  onHealthyPlayback: () -> Unit = {},
  onError: (String) -> Unit = {},
  modifier: Modifier = Modifier,
)
