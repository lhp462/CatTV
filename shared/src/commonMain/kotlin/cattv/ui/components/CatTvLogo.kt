package cattv.ui.components

import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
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
 * Caches its ear [Path] and [Stroke] inside [drawWithCache] so repaints allocate zero objects.
 */
@Composable
fun CatTvLogo(
  color: Color,
  screenColor: Color,
  modifier: Modifier = Modifier,
) {
  Spacer(
    modifier = modifier.drawWithCache {
      val s = minOf(size.width, size.height) / 100f
      val dx = (size.width - 100f * s) / 2f
      val dy = (size.height - 100f * s) / 2f
      val ears = Path().apply {
        moveTo(18f, 40f); lineTo(24f, 10f); lineTo(44f, 31f); close()
        moveTo(82f, 40f); lineTo(76f, 10f); lineTo(56f, 31f); close()
      }
      val earStroke = Stroke(width = 4f, join = StrokeJoin.Round)
      val bodyCorner = CornerRadius(14f)
      val screenCorner = CornerRadius(8f)
      onDrawBehind {
        if (s <= 0f) return@onDrawBehind
        scale(scale = s, pivot = Offset.Zero) {
          translate(dx / s, dy / s) {
            drawPath(ears, color)
            drawPath(ears, color, style = earStroke)
            drawRoundRect(color, topLeft = Offset(14f, 30f), size = Size(72f, 50f), cornerRadius = bodyCorner)
            drawRoundRect(screenColor, topLeft = Offset(23f, 39f), size = Size(54f, 32f), cornerRadius = screenCorner)
            drawOval(color, topLeft = Offset(34f, 49f), size = Size(10f, 12f))
            drawOval(color, topLeft = Offset(56f, 49f), size = Size(10f, 12f))
            drawLine(color, Offset(34f, 80f), Offset(28f, 90f), strokeWidth = 5f, cap = StrokeCap.Round)
            drawLine(color, Offset(66f, 80f), Offset(72f, 90f), strokeWidth = 5f, cap = StrokeCap.Round)
          }
        }
      }
    },
  )
}
