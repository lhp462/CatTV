package cattv.ui

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.LiveTv
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pets
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.WaterDrop
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cattv.model.Platform
import cattv.state.Screen
import cattv.theme.catTv
import cattv.theme.platformBrandColor
import cattv.ui.components.CatTvLogo
import cattv.ui.components.tvAwareClickable
import cattv.ui.system.currentScreenHeightDp

/** Width reserved for the collapsed rail; content is always laid out after this so expanding never relayouts content. */
val TvRailCollapsedWidth: Dp = 84.dp
private val TvRailExpandedWidth: Dp = 236.dp
private val NAV_RAIL_PLATFORMS: List<Platform> = Platform.entries.filter { it != Platform.Custom }

/**
 * Google-TV style navigation rail:
 * - Collapsed (84dp): icon-only, accent indicator on the active destination, live-count bubble.
 * - Expands to 236dp *as an overlay* the moment it receives D-pad focus, revealing labels & sections,
 *   then smoothly fades labels and collapses when focus moves into content (zero per-frame relayout).
 */
@Composable
fun TvNavigationRail(
  currentScreen: Screen,
  selectedPlatform: Platform,
  liveFollowedCount: Int,
  focusActiveItemSignal: Int,
  onRailFocusChanged: (Boolean) -> Unit,
  onHomeClick: () -> Unit,
  onPlatformClick: (Platform) -> Unit,
  onSearchClick: () -> Unit,
  onSyncClick: () -> Unit,
  onSettingsClick: () -> Unit,
  hasUpdate: Boolean = false,
  overscanSafeArea: Boolean = false,
  modifier: Modifier = Modifier,
) {
  val p = MaterialTheme.catTv
  var expanded by remember { mutableStateOf(false) }

  // Animated values are read only in layout / draw phases (Modifier.layout + graphicsLayer lambdas),
  // so expand/collapse never recomposes per frame.
  val device = cattv.ui.system.LocalDeviceProfile.current
  val motionMs = if (!device.preferences.animations) 0 else if (device.lightweight) 75 else 170
  val railWidthState = animateDpAsState(
    targetValue = if (expanded) TvRailExpandedWidth else TvRailCollapsedWidth,
    animationSpec = tween(durationMillis = motionMs),
    label = "railWidth",
  )
  val labelAlphaState = animateFloatAsState(
    targetValue = if (expanded) 1f else 0f,
    animationSpec = tween(durationMillis = if (expanded) motionMs else motionMs / 2),
    label = "railLabelAlpha",
  )
  val showLabels by remember(labelAlphaState) {
    derivedStateOf { expanded || labelAlphaState.value > 0.01f }
  }
  val labelAlpha: () -> Float = { labelAlphaState.value }

  val homeRequester = remember { FocusRequester() }
  val douyuRequester = remember { FocusRequester() }
  val huyaRequester = remember { FocusRequester() }
  val douyinRequester = remember { FocusRequester() }
  val bilibiliRequester = remember { FocusRequester() }
  val searchRequester = remember { FocusRequester() }
  val syncRequester = remember { FocusRequester() }
  val settingsRequester = remember { FocusRequester() }

  LaunchedEffect(focusActiveItemSignal) {
    if (focusActiveItemSignal <= 0) return@LaunchedEffect
    val target = when (currentScreen) {
      Screen.Home -> homeRequester
      Screen.Search -> searchRequester
      Screen.Sync -> syncRequester
      Screen.Settings -> settingsRequester
      Screen.Platform -> when (selectedPlatform) {
        Platform.Douyu -> douyuRequester
        Platform.Huya -> huyaRequester
        Platform.Douyin -> douyinRequester
        Platform.Bilibili -> bilibiliRequester
        else -> homeRequester
      }
      Screen.Player -> homeRequester
    }
    runCatching { target.requestFocus() }
  }

  val railBg = remember(p.isDark) {
    if (p.isDark) {
      Brush.horizontalGradient(listOf(Color(0xFA0A0D14), Color(0xF20C1018)))
    } else {
      Brush.horizontalGradient(listOf(Color(0xFAFFFFFF), Color(0xF5F7F9FC)))
    }
  }

  val screenHeightDp = currentScreenHeightDp()
  val availableHeightDp = (screenHeightDp - if (overscanSafeArea) 32.dp else 0.dp).coerceAtLeast(0.dp)
  val compact = availableHeightDp < 620.dp
  val needsScroll = availableHeightDp < 470.dp
  val verticalPad = if (compact) 12.dp else 22.dp
  val brandSize = if (compact) 38.dp else 44.dp
  val brandLogoSize = if (compact) 28.dp else 34.dp
  val brandBottomPad = if (compact) 12.dp else 20.dp
  val sectionGap = if (compact) 8.dp else 14.dp
  val itemHeight = if (compact) 42.dp else 48.dp

  val hairline = p.hairline
  Box(
    modifier = modifier
      .fillMaxHeight()
      .clipToBounds()
      .drawBehind {
        drawRect(railBg)
        val hw = 1.dp.toPx()
        drawRect(hairline, topLeft = Offset(size.width - hw, 0f), size = Size(hw, size.height))
      }
      .layout { measurable, constraints ->
        val w = railWidthState.value.roundToPx()
        val contentW = (if (showLabels) TvRailExpandedWidth else TvRailCollapsedWidth).roundToPx()
        val placeable = measurable.measure(constraints.copy(minWidth = contentW, maxWidth = contentW))
        layout(w, placeable.height) { placeable.place(0, 0) }
      }
      .onFocusChanged { state ->
        val has = state.hasFocus || state.isFocused
        if (expanded != has) expanded = has
        onRailFocusChanged(has)
      },
  ) {
    Column(
      modifier = Modifier
        .fillMaxHeight()
        .fillMaxWidth()
        .then(if (needsScroll) Modifier.verticalScroll(rememberScrollState()) else Modifier)
        .padding(horizontal = 14.dp, vertical = verticalPad),
    ) {
      // Brand mark
      Row(
        modifier = Modifier.padding(start = 6.dp, bottom = brandBottomPad),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
      ) {
        Box(
          modifier = Modifier
            .size(brandSize)
            .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(13.dp)),
          contentAlignment = Alignment.Center,
        ) {
          CatTvLogo(
            color = p.onAccent,
            screenColor = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(brandLogoSize),
          )
        }
        if (showLabels) {
          Column(modifier = Modifier.graphicsLayer { alpha = labelAlpha(); compositingStrategy = CompositingStrategy.ModulateAlpha }) {
            Text(
              text = "CatTV",
              style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
              color = p.textPrimary,
            )
            Text(
              text = "直播聚合",
              style = MaterialTheme.typography.labelSmall,
              color = p.textTertiary,
            )
          }
        }
      }

      RailItem(
        label = "我的关注",
        icon = Icons.Default.Favorite,
        selected = currentScreen == Screen.Home,
        badgeCount = liveFollowedCount,
        expanded = expanded,
        showLabels = showLabels,
        labelAlpha = labelAlpha,
        itemHeight = itemHeight,
        focusRequester = homeRequester,
        onClick = onHomeClick,
      )

      Spacer(modifier = Modifier.height(sectionGap))
      RailSectionLabel(text = "直播平台", showLabels = showLabels, alpha = labelAlpha)

      NAV_RAIL_PLATFORMS.forEach { platform ->
        val icon = when (platform) {
          Platform.Douyu -> Icons.Default.WaterDrop
          Platform.Huya -> Icons.Default.Pets
          Platform.Douyin -> Icons.Default.MusicNote
          Platform.Bilibili -> Icons.Default.LiveTv
          Platform.Custom -> Icons.Default.LiveTv
        }
        val requester = when (platform) {
          Platform.Douyu -> douyuRequester
          Platform.Huya -> huyaRequester
          Platform.Douyin -> douyinRequester
          Platform.Bilibili -> bilibiliRequester
          Platform.Custom -> null
        }
        RailItem(
          label = platform.title,
          icon = icon,
          selected = currentScreen == Screen.Platform && selectedPlatform == platform,
          brandColor = platformBrandColor(platform),
          expanded = expanded,
          showLabels = showLabels,
          labelAlpha = labelAlpha,
          itemHeight = itemHeight,
          focusRequester = requester,
          onClick = { onPlatformClick(platform) },
        )
      }

      if (needsScroll) {
        Spacer(modifier = Modifier.height(10.dp))
      } else {
        Spacer(modifier = Modifier.weight(1f))
      }

      RailItem(
        label = "搜索",
        icon = Icons.Default.Search,
        selected = currentScreen == Screen.Search,
        expanded = expanded,
        showLabels = showLabels,
        labelAlpha = labelAlpha,
        itemHeight = itemHeight,
        focusRequester = searchRequester,
        onClick = onSearchClick,
      )
      RailItem(
        label = "多端同步",
        icon = Icons.Default.Devices,
        selected = currentScreen == Screen.Sync,
        expanded = expanded,
        showLabels = showLabels,
        labelAlpha = labelAlpha,
        itemHeight = itemHeight,
        focusRequester = syncRequester,
        onClick = onSyncClick,
      )
      RailItem(
        label = "设置",
        icon = Icons.Default.Settings,
        selected = currentScreen == Screen.Settings,
        showAlertDot = hasUpdate,
        expandedBadgeText = if (hasUpdate) "新版本" else null,
        expanded = expanded,
        showLabels = showLabels,
        labelAlpha = labelAlpha,
        itemHeight = itemHeight,
        focusRequester = settingsRequester,
        onClick = onSettingsClick,
      )
    }
  }
}

@Composable
private fun RailSectionLabel(text: String, showLabels: Boolean, alpha: () -> Float) {
  Box(
    modifier = Modifier
      .height(22.dp)
      .padding(start = 14.dp),
    contentAlignment = Alignment.CenterStart,
  ) {
    if (showLabels) {
      Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.catTv.textTertiary,
        modifier = Modifier.graphicsLayer { this.alpha = alpha(); compositingStrategy = CompositingStrategy.ModulateAlpha },
      )
    }
  }
}

@Composable
private fun RailItem(
  label: String,
  icon: ImageVector,
  selected: Boolean,
  expanded: Boolean,
  showLabels: Boolean,
  labelAlpha: () -> Float,
  onClick: () -> Unit,
  badgeCount: Int = 0,
  showAlertDot: Boolean = false,
  expandedBadgeText: String? = null,
  brandColor: Color? = null,
  itemHeight: Dp = 48.dp,
  focusRequester: FocusRequester? = null,
) {
  val p = MaterialTheme.catTv
  var isFocused by remember { mutableStateOf(false) }
  val shape = RoundedCornerShape(14.dp)

  val bg = when {
    isFocused -> p.focus
    selected && expanded -> p.accentSoft
    else -> Color.Transparent
  }
  val iconTint = when {
    isFocused -> p.onFocus
    selected -> p.accent
    else -> p.textSecondary
  }
  val labelColor = when {
    isFocused -> p.onFocus
    selected -> p.textPrimary
    else -> p.textSecondary
  }

  Box(
    modifier = Modifier
      .fillMaxWidth()
      .padding(vertical = 2.dp)
      .semantics {
        this.role = Role.Tab
        this.selected = selected
      }
      .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
      .onFocusChanged { isFocused = it.isFocused }
      .background(bg, shape)
      .tvAwareClickable(shape, onClick)
      .height(itemHeight),
    contentAlignment = Alignment.CenterStart,
  ) {
    if (selected && !isFocused) {
      Box(
        modifier = Modifier
          .align(Alignment.CenterStart)
          .width(3.dp)
          .height(22.dp)
          .background(p.accent, RoundedCornerShape(2.dp)),
      )
    }

    Row(
      modifier = Modifier.padding(start = 15.dp, end = 12.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
      Box(modifier = Modifier.size(26.dp), contentAlignment = Alignment.Center) {
        Icon(
          imageVector = icon,
          contentDescription = if (showLabels) null else label,
          tint = iconTint,
          modifier = Modifier.size(23.dp),
        )
        if (brandColor != null) {
          Box(
            modifier = Modifier
              .align(Alignment.BottomEnd)
              .offset(x = 2.dp, y = 2.dp)
              .size(8.dp)
              .background(brandColor, CircleShape),
          )
        }
        if (badgeCount > 0 && !showLabels) {
          Box(
            modifier = Modifier
              .align(Alignment.TopEnd)
              .offset(x = 8.dp, y = (-6).dp)
              .background(p.live, CircleShape)
              .padding(horizontal = 5.dp, vertical = 1.dp),
            contentAlignment = Alignment.Center,
          ) {
            Text(
              text = if (badgeCount > 99) "99+" else badgeCount.toString(),
              fontSize = 9.sp,
              fontWeight = FontWeight.Bold,
              color = Color.White,
              maxLines = 1,
            )
          }
        } else if (showAlertDot && !showLabels) {
          Box(
            modifier = Modifier
              .align(Alignment.TopEnd)
              .offset(x = 3.dp, y = (-2).dp)
              .size(8.dp)
              .background(p.live, CircleShape),
          )
        }
      }

      if (showLabels) {
        Row(
          modifier = Modifier
            .weight(1f)
            .graphicsLayer { alpha = labelAlpha(); compositingStrategy = CompositingStrategy.ModulateAlpha },
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.SpaceBetween,
        ) {
          Text(
            text = label,
            style = MaterialTheme.typography.titleSmall.copy(
              fontWeight = if (selected || isFocused) FontWeight.Bold else FontWeight.Medium,
            ),
            color = labelColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          if (badgeCount > 0) {
            Text(
              text = "$badgeCount 直播",
              style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
              color = if (isFocused) p.live else p.live.copy(alpha = 0.95f),
              maxLines = 1,
            )
          } else if (!expandedBadgeText.isNullOrBlank()) {
            Box(
              modifier = Modifier
                .background(if (isFocused) p.live else p.live.copy(alpha = 0.92f), CircleShape)
                .padding(horizontal = 7.dp, vertical = 2.dp),
            ) {
              Text(
                text = expandedBadgeText,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                color = Color.White,
                maxLines = 1,
              )
            }
          }
        }
      }
    }
  }
}
