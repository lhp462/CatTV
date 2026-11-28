package cattv.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import cattv.theme.catTv
import cattv.ui.system.LocalIsTv

/**
 * Cinematic app backdrop: one opaque canvas fill + two soft light pools, each drawn only inside its own
 * bounding rect (not full-screen) to keep GPU fill-rate low. Fully cached in [drawWithCache], no blur.
 */
@Composable
fun CatTvBackground(
  skipGradient: Boolean = false,
  content: @Composable () -> Unit,
) {
  if (skipGradient) {
    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
      content()
    }
    return
  }

  val p = MaterialTheme.catTv
  val isTv = LocalIsTv

  Box(
    modifier = Modifier
      .fillMaxSize()
      .drawWithCache {
        val w = size.width.coerceAtLeast(1f)
        val h = size.height.coerceAtLeast(1f)

        val accentCenter = Offset(w * 0.90f, 0f)
        val accentRadius = w * (if (isTv) 0.42f else 0.70f)
        val accentBrush = Brush.radialGradient(
          colors = listOf(p.accent.copy(alpha = if (p.isDark) 0.07f else 0.06f), Color.Transparent),
          center = accentCenter,
          radius = accentRadius,
        )
        val accentTopLeft = Offset((accentCenter.x - accentRadius).coerceAtLeast(0f), 0f)
        val accentSize = Size(w - accentTopLeft.x, accentRadius.coerceAtMost(h))

        val coolCenter = Offset(w * 0.05f, h)
        val coolRadius = w * (if (isTv) 0.40f else 0.80f)
        val coolBrush = Brush.radialGradient(
          colors = listOf(Color(0xFF3B82F6).copy(alpha = if (p.isDark) 0.05f else 0.035f), Color.Transparent),
          center = coolCenter,
          radius = coolRadius,
        )
        val coolTopLeft = Offset(0f, (h - coolRadius).coerceAtLeast(0f))
        val coolSize = Size((coolCenter.x + coolRadius).coerceAtMost(w), h - coolTopLeft.y)

        onDrawBehind {
          drawRect(color = p.canvas)
          drawRect(brush = accentBrush, topLeft = accentTopLeft, size = accentSize)
          drawRect(brush = coolBrush, topLeft = coolTopLeft, size = coolSize)
        }
      },
  ) {
    content()
  }
}
