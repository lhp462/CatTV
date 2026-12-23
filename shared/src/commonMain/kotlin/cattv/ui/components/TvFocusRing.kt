package cattv.ui.components

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import cattv.theme.catTv
import cattv.ui.system.LocalDeviceProfile
import cattv.ui.system.LocalIsTv

/**
 * Click handling tuned for render cost:
 * - TV: no clip layer and no ripple (the focus "lift" already gives feedback) → zero extra RenderNodes.
 * - Touch: clip to [shape] so the ripple stays inside rounded corners.
 */
@Composable
fun Modifier.tvAwareClickable(shape: Shape, onClick: () -> Unit): Modifier {
  return if (LocalIsTv) {
    this.clickable(
      interactionSource = remember { MutableInteractionSource() },
      indication = null,
      onClick = onClick,
    )
  } else {
    this.clip(shape).clickable(onClick = onClick)
  }
}

/**
 * Premium TV focus indication ("lift"):
 * - gentle spring scale-up,
 * - crisp outset ring drawn with a small gap around the element (Google TV / tvOS style),
 * - soft two-stroke halo instead of a GPU blur so it stays essentially free on Mali-G31 class GPUs.
 *
 * The ring is drawn *outside* the scale layer (manually scaled), so the same single RenderNode can also
 * clip the content to [shape] when [clipContent] is set: one layer per card instead of two.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Modifier.tvFocusRing(
  shape: Shape,
  enabled: Boolean = true,
  width: Dp = 2.5.dp,
  focusedScale: Float? = null,
  selected: Boolean = false,
  matchChildFocus: Boolean = false,
  drawRing: Boolean = true,
  ringGap: Dp = 3.dp,
  clipContent: Boolean = false,
  staticRing: Boolean = false,
  onFocusedChanged: ((Boolean) -> Unit)? = null,
): Modifier {
  if (!enabled) return if (clipContent) this.clip(shape) else this
  val profile = LocalDeviceProfile.current
  // Short-circuit with zero Modifier/animation allocations on pure touch devices when no D-pad is active.
  if (!profile.isTv && !profile.dpadDetected) return if (clipContent) this.clip(shape) else this

  val isTv = profile.isTv
  var focused by remember { mutableStateOf(false) }
  val lite = profile.lightweight
  if ((lite || staticRing) && drawRing && !matchChildFocus && onFocusedChanged == null) {
    // Focusable already scrolls its bounds into view. A static ring needs no extra
    // scroll request, scale layer, animation clock or recomposition per key event.
    val color = MaterialTheme.catTv.focus
    val ring = drawWithCache {
      val stroke = Stroke(width.toPx())
      val inset = ringGap.toPx() + stroke.width / 2f
      val outline = shape.createOutline(
        Size(size.width + 2 * inset, size.height + 2 * inset), layoutDirection, this,
      )
      onDrawWithContent {
        drawContent()
        if (focused) translate(-inset, -inset) {
          drawOutline(outline, color, style = stroke)
        }
      }
    }.onFocusChanged { focused = it.isFocused }
    return if (clipContent) ring.clip(shape) else ring
  }
  val bringIntoViewRequester = remember { BringIntoViewRequester() }
  val animate = profile.preferences.animations
  androidx.compose.runtime.LaunchedEffect(focused) {
    // A new focus event cancels the previous scroll before it can pull the grid back.
    if (focused) {
      androidx.compose.runtime.withFrameNanos { }
      bringIntoViewRequester.bringIntoView()
    }
  }

  val targetScale = when {
    !focused || !animate -> 1.0f
    lite -> minOf(focusedScale ?: 1.02f, 1.02f)
    focusedScale != null -> focusedScale
    isTv -> 1.05f
    else -> 1.0f
  }
  val scaleState = animateFloatAsState(
    targetValue = targetScale,
    animationSpec = if (!animate || lite) tween(if (animate) 80 else 0) else spring(
      dampingRatio = Spring.DampingRatioNoBouncy,
      stiffness = Spring.StiffnessMediumLow,
    ),
    label = "tvFocusScale",
  )
  val ringAlphaState = if (drawRing) {
    animateFloatAsState(
      targetValue = if (focused) 1f else 0f,
      animationSpec = tween(durationMillis = if (!animate || lite) 0 else if (focused) 120 else 80),
      label = "tvFocusRingAlpha",
    )
  } else {
    null
  }

  val palette = MaterialTheme.catTv
  val ringColor = palette.focus
  val haloColor = if (palette.isDark) palette.focus else palette.accent

  var result = this
    .zIndex(if (focused) 1f else 0f)
    .graphicsLayer {
      // Read animated scale in the layer phase only (no recomposition per animation frame).
      // Keeping CompositingStrategy.Auto avoids per-card Offscreen FBO allocations and tile-GPU flushes
      // on focus transitions and grid scrolls across all Android TV & mobile GPUs.
      val s = scaleState.value
      scaleX = s
      scaleY = s
    }

  if (drawRing || clipContent) {
    result = result.drawWithCache {
      val strokePx = width.toPx()
      val gapPx = ringGap.toPx()
      val haloInset = gapPx + strokePx + 2.dp.toPx()
      val haloOutline = if (drawRing && !lite) {
        shape.createOutline(
          Size(size.width + haloInset * 2, size.height + haloInset * 2),
          layoutDirection,
          this,
        )
      } else {
        null
      }
      val haloStroke = if (drawRing && !lite) Stroke(width = 6.dp.toPx()) else null
      val inset = gapPx + strokePx / 2f
      val ringOutline = if (drawRing) {
        shape.createOutline(
          Size(size.width + inset * 2, size.height + inset * 2),
          layoutDirection,
          this,
        )
      } else {
        null
      }
      val ringStroke = if (drawRing) Stroke(width = strokePx) else null
      val contentClip: Path? = if (clipContent) {
        Path().apply { addOutline(shape.createOutline(size, layoutDirection, this@drawWithCache)) }
      } else {
        null
      }
      onDrawWithContent {
        if (contentClip != null) {
          clipPath(contentClip) { this@onDrawWithContent.drawContent() }
        } else {
          drawContent()
        }
        if (!drawRing || ringAlphaState == null) return@onDrawWithContent
        val a = ringAlphaState.value
        if (a <= 0.01f) return@onDrawWithContent
        if (haloOutline != null && haloStroke != null) {
          translate(-haloInset, -haloInset) {
            drawOutline(outline = haloOutline, color = haloColor.copy(alpha = 0.10f * a), style = haloStroke)
          }
        }
        if (ringOutline != null && ringStroke != null) {
          translate(-inset, -inset) {
            drawOutline(
              outline = ringOutline,
              color = ringColor.copy(alpha = a * (if (selected) 1f else 0.96f)),
              style = ringStroke,
            )
          }
        }
      }
    }
  }

  return result
    .bringIntoViewRequester(bringIntoViewRequester)
    .onFocusChanged { state ->
      val next = if (matchChildFocus) (state.isFocused || state.hasFocus) else state.isFocused
      if (focused != next) {
        focused = next
        onFocusedChanged?.invoke(next)
      }
    }
}
