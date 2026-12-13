package cattv.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import cattv.model.Streamer
import cattv.theme.catTv
import cattv.ui.system.LocalIsTv
import cattv.util.formatViewerCountWanIfNeeded
import cattv.util.normalizeHttpUrl
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val OFFLINE_COVER_OVERLAY = Color(0x99080B11)
private val OFFLINE_SEARCH_OVERLAY = Color(0x73080B11)

enum class StreamerCardStyle {
  Grid,
  Search,
}

@Composable
internal fun Modifier.tvMenuKeySupport(
  onMenuAction: (() -> Unit)?,
): Modifier {
  if (onMenuAction == null) return this
  val scope = rememberCoroutineScope()
  val onMenuLatest by rememberUpdatedState(onMenuAction)
  var holdJob by remember { mutableStateOf<Job?>(null) }
  var longPressTriggered by remember { mutableStateOf(false) }

  DisposableEffect(Unit) {
    onDispose {
      holdJob?.cancel()
      holdJob = null
      longPressTriggered = false
    }
  }

  return this
    .onFocusChanged { state ->
      if (!state.isFocused && !state.hasFocus) {
        holdJob?.cancel()
        holdJob = null
        longPressTriggered = false
      }
    }
    .onPreviewKeyEvent { event ->
      when (event.key) {
        Key.Menu,
        Key.Info,
        Key.Guide,
        Key.Settings,
        Key.Bookmark,
        -> {
          if (event.type == KeyEventType.KeyDown) {
            holdJob?.cancel()
            holdJob = null
            longPressTriggered = false
            onMenuLatest()
          }
          true
        }
        Key.DirectionCenter,
        Key.Enter,
        Key.NumPadEnter,
        -> {
          when (event.type) {
            KeyEventType.KeyDown -> {
              if (longPressTriggered) {
                true
              } else if (holdJob == null) {
                holdJob = scope.launch {
                  delay(430L)
                  longPressTriggered = true
                  holdJob = null
                  onMenuLatest()
                }
                false
              } else {
                // Consume key-repeat KeyDown while hold timer is already armed
                true
              }
            }
            KeyEventType.KeyUp -> {
              holdJob?.cancel()
              holdJob = null
              if (longPressTriggered) {
                longPressTriggered = false
                true
              } else {
                false
              }
            }
            else -> false
          }
        }
        else -> false
      }
    }
}

/**
 * Premium poster-style live card.
 * Cover carries only glanceable status (LIVE / viewers / platform) on soft scrims; text sits below on a calm surface.
 * TV focus lifts the card (scale + raised surface + outset white ring) for instant couch readability.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun StreamerCard(
  streamer: Streamer,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
  followed: Boolean = false,
  onToggleFollow: (() -> Unit)? = null,
  onMenuAction: (() -> Unit)? = null,
  showPlatformBadge: Boolean = false,
  style: StreamerCardStyle = StreamerCardStyle.Grid,
) {
  val isTv = LocalIsTv
  if (style == StreamerCardStyle.Search && !isTv) {
    StreamerSearchCard(
      streamer = streamer,
      onClick = onClick,
      followed = followed,
      onToggleFollow = onToggleFollow,
      modifier = modifier,
    )
    return
  }

  val p = MaterialTheme.catTv
  val shape = RoundedCornerShape(if (isTv) 16.dp else 14.dp)
  val cover = remember(streamer.coverUrl, streamer.avatarUrl) {
    normalizeHttpUrl(streamer.coverUrl) ?: normalizeHttpUrl(streamer.avatarUrl)
  }
  val avatar = remember(streamer.avatarUrl) { normalizeHttpUrl(streamer.avatarUrl) }
  val formattedViewer = remember(streamer.viewerText) {
    streamer.viewerText.takeIf { it.isNotBlank() }?.let(::formatViewerCountWanIfNeeded)
  }
  val offline = !streamer.isLive
  var isFocused by remember { mutableStateOf(false) }

  val device = cattv.ui.system.LocalDeviceProfile.current
  val cardColor = if (isFocused) p.surfaceRaised else p.surface
  val borderColor = if (isFocused) Color.Transparent else p.hairline

  // Overdraw-lean structure (no full-card Surface fill beneath the cover):
  // cover area = opaque placeholder + image; info area = card color. Badges carry their own backgrounds,
  // so no full-cover scrim pass is needed either.
  Column(
    modifier = modifier
      .fillMaxWidth()
      .tvFocusRing(
        shape = shape,
        width = if (isTv) 2.5.dp else 2.dp,
        focusedScale = if (isTv) 1.05f else 1.0f,
        clipContent = true,
        // The lightweight ring draws focus independently, without re-composing the card.
        onFocusedChanged = if (device.lightweight) null else ({ isFocused = it }),
      )
      .tvMenuKeySupport(onMenuAction)
      .border(BorderStroke(1.dp, borderColor), shape)
      .then(
        if (isTv) {
          Modifier.clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            onClick = onClick,
          )
        } else {
          Modifier.clickable(onClick = onClick)
        },
      ),
  ) {
    Column {
      Box(
        modifier = Modifier
          .fillMaxWidth()
          .aspectRatio(16f / 9f)
          .background(p.surface),
      ) {
        // Fallback initial sits behind the cover so broken/slow image loads never leave a blank card.
        Text(
          text = streamer.name.take(1),
          modifier = Modifier.align(Alignment.Center),
          color = p.textTertiary,
          style = MaterialTheme.typography.headlineSmall,
        )
        if (cover != null) {
          NetworkImage(
            url = cover,
            liveCover = !offline && !streamer.coverUrl.isNullOrBlank(),
            contentDescription = streamer.title,
            modifier = Modifier.matchParentSize(),
          )
          if (offline) {
            Box(modifier = Modifier.matchParentSize().background(OFFLINE_COVER_OVERLAY))
          }
        }

        Row(
          modifier = Modifier
            .align(Alignment.TopStart)
            .padding(8.dp),
          horizontalArrangement = Arrangement.spacedBy(6.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          if (streamer.isLive) {
            LiveBadge()
          } else {
            GlassTag(text = "未开播")
          }
          if (showPlatformBadge || style == StreamerCardStyle.Search) {
            PlatformTag(platform = streamer.platform)
          }
        }

        if (formattedViewer != null && streamer.isLive) {
          ViewerTag(
            text = formattedViewer,
            modifier = Modifier
              .align(Alignment.BottomEnd)
              .padding(8.dp),
          )
        }
      }

      Column(
        modifier = Modifier
          .fillMaxWidth()
          .background(cardColor)
          .padding(
            start = if (isTv) 14.dp else 11.dp,
            end = if (isTv) 14.dp else 11.dp,
            top = if (isTv) 11.dp else 9.dp,
            bottom = if (isTv) 12.dp else 10.dp,
          ),
        verticalArrangement = Arrangement.spacedBy(if (isTv) 7.dp else 5.dp),
      ) {
        Text(
          text = streamer.title.ifBlank { "${streamer.name} 的直播间" },
          style = (if (isTv) MaterialTheme.typography.titleSmall else MaterialTheme.typography.labelLarge)
            .copy(fontWeight = FontWeight.SemiBold),
          color = if (offline && !isFocused) p.textSecondary else p.textPrimary,
          modifier = if (isFocused && device.preferences.animations && !device.lightweight) {
            Modifier.basicMarquee(iterations = 1, initialDelayMillis = 850)
          } else Modifier,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )

        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Box(
            modifier = Modifier
              .size(if (isTv) 22.dp else 18.dp)
              .background(p.surfaceMuted, CircleShape),
            contentAlignment = Alignment.Center,
          ) {
            if (avatar != null && !device.lightweight) {
              NetworkImage(
                url = avatar,
                contentDescription = null,
                modifier = Modifier.matchParentSize(),
                circleCrop = true,
              )
            } else {
              Text(streamer.name.take(1), color = p.textSecondary, style = MaterialTheme.typography.labelSmall)
            }
          }

          Text(
            text = streamer.name,
            style = if (isTv) MaterialTheme.typography.labelLarge else MaterialTheme.typography.labelMedium,
            color = p.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
          )

          if (followed) {
            Icon(
              imageVector = Icons.Default.Favorite,
              contentDescription = "已关注",
              tint = p.accent,
              modifier = Modifier.size(if (isTv) 15.dp else 13.dp),
            )
          }
        }
      }
    }
  }
}

@Composable
private fun StreamerSearchCard(
  streamer: Streamer,
  onClick: () -> Unit,
  followed: Boolean,
  onToggleFollow: (() -> Unit)?,
  modifier: Modifier = Modifier,
) {
  val p = MaterialTheme.catTv
  val shape = RoundedCornerShape(16.dp)
  val cover = remember(streamer.coverUrl, streamer.avatarUrl) {
    normalizeHttpUrl(streamer.coverUrl) ?: normalizeHttpUrl(streamer.avatarUrl)
  }
  val viewer = remember(streamer.viewerText) {
    streamer.viewerText.takeIf { it.isNotBlank() }?.let(::formatViewerCountWanIfNeeded)
  }
  val offline = !streamer.isLive

  Surface(
    modifier = modifier
      .fillMaxWidth()
      .tvFocusRing(shape)
      .clip(shape)
      .clickable(onClick = onClick),
    shape = shape,
    color = p.surface,
    tonalElevation = 0.dp,
    shadowElevation = if (p.isDark) 0.dp else 1.dp,
    border = BorderStroke(1.dp, p.hairline),
  ) {
    Row(
      modifier = Modifier.padding(10.dp),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Box(
        modifier = Modifier
          .width(112.dp)
          .height(63.dp)
          .clip(RoundedCornerShape(11.dp))
          .background(p.placeholder),
      ) {
        Text(
          text = streamer.name.take(1),
          modifier = Modifier.align(Alignment.Center),
          color = p.textTertiary,
          style = MaterialTheme.typography.titleLarge,
        )
        if (cover != null) {
          NetworkImage(
            url = cover,
            liveCover = !offline && !streamer.coverUrl.isNullOrBlank(),
            contentDescription = streamer.title,
            modifier = Modifier.matchParentSize(),
          )
          if (offline) {
            Box(modifier = Modifier.matchParentSize().background(OFFLINE_SEARCH_OVERLAY))
          }
        }
        Box(modifier = Modifier.align(Alignment.TopStart).padding(5.dp)) {
          if (streamer.isLive) LiveBadge() else GlassTag(text = "未开播")
        }
      }

      Column(
        modifier = Modifier.weight(1f),
        verticalArrangement = Arrangement.spacedBy(5.dp),
      ) {
        Text(
          text = streamer.title.ifBlank { "${streamer.name} 的直播间" },
          style = MaterialTheme.typography.titleSmall,
          color = p.textPrimary,
          maxLines = 2,
          overflow = TextOverflow.Ellipsis,
        )

        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Text(
            text = streamer.name,
            style = MaterialTheme.typography.labelMedium,
            color = p.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
          )
          if (viewer != null) {
            Text(
              text = "· $viewer",
              style = MaterialTheme.typography.labelMedium,
              color = p.textTertiary,
              maxLines = 1,
            )
          }
        }
      }

      if (onToggleFollow != null) {
        IconButton(onClick = onToggleFollow) {
          Icon(
            imageVector = if (followed) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
            contentDescription = if (followed) "取消关注" else "关注",
            tint = if (followed) p.accent else p.textTertiary,
          )
        }
      }
    }
  }
}
