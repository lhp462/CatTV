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
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import cattv.theme.catTv
import cattv.ui.system.LocalDeviceProfile
import cattv.ui.system.LocalIsTv
import kotlinx.coroutines.launch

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
  cacheWhenIdle: Boolean = false,
  onFocusedChanged: ((Boolean) -> Unit)? = null,
): Modifier {
  if (!enabled) return if (clipContent) this.clip(shape) else this
  val profile = LocalDeviceProfile.current
  // Short-circuit with zero Modifier/animation allocations on pure touch devices when no D-pad is active.
  if (!profile.isTv && !profile.dpadDetected) return if (clipContent) this.clip(shape) else this

  val isTv = profile.isTv
  var focused by remember { mutableStateOf(false) }
  val bringIntoViewRequester = remember { BringIntoViewRequester() }
  val scope = rememberCoroutineScope()

  val targetScale = when {
    !focused -> 1.0f
    focusedScale != null -> focusedScale
    isTv -> 1.05f
    else -> 1.0f
  }
  val scaleState = animateFloatAsState(
    targetValue = targetScale,
    animationSpec = spring(
      dampingRatio = Spring.DampingRatioNoBouncy,
      stiffness = Spring.StiffnessMediumLow,
    ),
    label = "tvFocusScale",
  )
  val ringAlphaState = animateFloatAsState(
    targetValue = if (focused) 1f else 0f,
    animationSpec = tween(durationMillis = if (focused) 140 else 90),
    label = "tvFocusRingAlpha",
  )

  val palette = MaterialTheme.catTv
  val ringColor = palette.focus
  val haloColor = if (palette.isDark) palette.focus else palette.accent

  return this
    .zIndex(if (focused) 1f else 0f)
    .graphicsLayer {
      // Read animated scale in the layer phase only (no recomposition per animation frame).
      // The ring is drawn inside this same layer (no clipToBounds), so focus animation damage stays card-local.
      val s = scaleState.value
      scaleX = s
      scaleY = s
      if (cacheWhenIdle && profile.supportsIdleCardLayerCache) {
        // Idle (unfocused, settled) cards are rasterized once into a retained GPU layer, so every later frame
        // (focus moves elsewhere, grid scroll) composites a single textured quad instead of re-issuing ~15 draw ops.
        // While focused/animating we draw directly for pixel-crisp text at the lifted scale.
        val idle = s == 1f && ringAlphaState.value <= 0.01f
        compositingStrategy = if (idle) CompositingStrategy.Offscreen else CompositingStrategy.Auto
      }
    }
    .drawWithCache {
      // Outlines are rebuilt only when size/shape change; the animated alpha is read in the draw phase only,
      // so focus transitions never allocate or recompose.
      val strokePx = width.toPx()
      val gapPx = ringGap.toPx()
      val haloInset = gapPx + strokePx + 2.dp.toPx()
      val haloOutline = shape.createOutline(
        Size(size.width + haloInset * 2, size.height + haloInset * 2),
        layoutDirection,
        this,
      )
      val haloStroke = Stroke(width = 6.dp.toPx())
      val inset = gapPx + strokePx / 2f
      val ringOutline = shape.createOutline(
        Size(size.width + inset * 2, size.height + inset * 2),
        layoutDirection,
        this,
      )
      val ringStroke = Stroke(width = strokePx)
      // Canvas-level rounded clip (analytic rrect in Skia) instead of an extra clipping RenderNode.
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
        val a = ringAlphaState.value
        if (!drawRing || a <= 0.01f) return@onDrawWithContent
        translate(-haloInset, -haloInset) {
          drawOutline(outline = haloOutline, color = haloColor.copy(alpha = 0.10f * a), style = haloStroke)
        }
        translate(-inset, -inset) {
          drawOutline(
            outline = ringOutline,
            color = ringColor.copy(alpha = a * (if (selected) 1f else 0.96f)),
            style = ringStroke,
          )
        }
      }
    }
    .bringIntoViewRequester(bringIntoViewRequester)
    .onFocusChanged { state ->
      val next = if (matchChildFocus) (state.isFocused || state.hasFocus) else state.isFocused
      if (focused != next) {
        focused = next
        onFocusedChanged?.invoke(next)
      }
      if (next) {
        scope.launch {
          runCatching { bringIntoViewRequester.bringIntoView() }
        }
      }
    }
}
