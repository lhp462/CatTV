package cattv.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import cattv.ui.player.StreamPlaybackStats

@Composable
internal fun PlaybackDiagnostics(state: State<StreamPlaybackStats>, reconnect: Int, firstFrameMs: Long?, lastIssue: String?) {
  val stats = state.value
  val render = if (stats.colorSafeActive) "色彩保护" else "标准渲染"
  val decoder = stats.decoderName.ifBlank { if (stats.softwareDecodeActive) "兼容软解" else "自动解码" }
  val frame = firstFrameMs?.let { "$it ms" } ?: "等待中"
  Text(
    text = listOfNotNull(stats.summaryLabel, "$render · $decoder · 增强 ${stats.sharpenMode.label}",
      "首帧 $frame", lastIssue?.let { "上次异常 $it" },
      "缓冲 ${stats.bufferedMs} ms · 掉帧 ${stats.droppedFrames}（最近 +${stats.recentDroppedFrames}） · 当前重试 $reconnect").joinToString("\n"),
    modifier = Modifier.padding(16.dp).background(Color.Black.copy(alpha = 0.76f), RoundedCornerShape(10.dp)).padding(12.dp),
    color = Color.White, style = MaterialTheme.typography.labelMedium,
  )
}
