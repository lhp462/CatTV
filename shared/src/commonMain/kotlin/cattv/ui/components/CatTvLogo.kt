package cattv.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate

/**
 * CatTV brand mark (TV set with cat ears), drawn from the same 100-unit geometry as the launcher icon.
 * [color] paints the silhouette; [screenColor] fills the screen (eyes reuse [color]).
 */
@Composable
fun CatTvLogo(
  color: Color,
  screenColor: Color,
  modifier: Modifier = Modifier,
) {
  Canvas(modifier = modifier) {
    val s = minOf(size.width, size.height) / 100f
    val dx = (size.width - 100f * s) / 2f
    val dy = (size.height - 100f * s) / 2f
    scale(scale = s, pivot = Offset.Zero) {
      translate(dx / s, dy / s) {
        val ears = Path().apply {
          moveTo(18f, 40f); lineTo(24f, 10f); lineTo(44f, 31f); close()
          moveTo(82f, 40f); lineTo(76f, 10f); lineTo(56f, 31f); close()
        }
        drawPath(ears, color)
        drawPath(ears, color, style = Stroke(width = 4f, join = StrokeJoin.Round))
        drawRoundRect(color, topLeft = Offset(14f, 30f), size = Size(72f, 50f), cornerRadius = CornerRadius(14f))
        drawRoundRect(screenColor, topLeft = Offset(23f, 39f), size = Size(54f, 32f), cornerRadius = CornerRadius(8f))
        drawOval(color, topLeft = Offset(34f, 49f), size = Size(10f, 12f))
        drawOval(color, topLeft = Offset(56f, 49f), size = Size(10f, 12f))
        drawLine(color, Offset(34f, 80f), Offset(28f, 90f), strokeWidth = 5f, cap = StrokeCap.Round)
        drawLine(color, Offset(66f, 80f), Offset(72f, 90f), strokeWidth = 5f, cap = StrokeCap.Round)
      }
    }
  }
}
