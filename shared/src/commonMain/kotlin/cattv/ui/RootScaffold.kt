package cattv.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import cattv.model.Platform
import cattv.state.AppState
import cattv.state.Screen
import cattv.theme.catTv
import cattv.ui.components.BilibiliLoginDialog
import cattv.ui.components.DouyuLoginDialog
import cattv.ui.components.tvFocusRing
import cattv.ui.screens.HomeScreen
import cattv.ui.screens.PlatformScreen
import cattv.ui.screens.PlayerScreen
import cattv.ui.screens.SearchScreen
import cattv.ui.screens.SettingsScreen
import cattv.ui.screens.SyncScreen
import cattv.ui.system.LocalIsTv
import cattv.ui.system.PlatformBackHandler
import cattv.update.AppUpdateSession
import cattv.update.rememberAppUpdateSession
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RootScaffold(appState: AppState) {
  val isTv = LocalIsTv
  var showBilibiliLoginDialog by remember { mutableStateOf(false) }
  var bilibiliLoggedIn by remember { mutableStateOf(false) }
  var showDouyuLoginDialog by remember { mutableStateOf(false) }
  var douyuLoggedIn by remember { mutableStateOf(false) }
  val scope = rememberCoroutineScope()
  val updateSession = rememberAppUpdateSession()

  LaunchedEffect(Unit) {
    // Check GitHub Releases automatically on every app startup (silent if unreachable).
    updateSession.checkOnStartup()
    bilibiliLoggedIn = !runCatching { appState.repo.getBilibiliCookie() }.getOrNull().isNullOrBlank()
    douyuLoggedIn = !runCatching { appState.repo.getDouyuCookie() }.getOrNull().isNullOrBlank()
    if (appState.followedStreamers.isNotEmpty()) {
      runCatching { appState.refreshFollowedStreamerCards() }
    }
  }

  LaunchedEffect(updateSession.startupBannerRelease) {
    if (updateSession.startupBannerRelease != null) {
      delay(6_500L)
      updateSession.dismissStartupBanner()
    }
  }

  LaunchedEffect(appState.currentScreen, appState.selectedPlatform) {
    if (appState.currentScreen != Screen.Platform) {
      appState.platformSwitchLoading = false
    }
    if (appState.selectedPlatform == Platform.Bilibili || appState.currentScreen == Screen.Player) {
      bilibiliLoggedIn = !runCatching { appState.repo.getBilibiliCookie() }.getOrNull().isNullOrBlank()
    }
    if (appState.selectedPlatform == Platform.Douyu || appState.currentScreen == Screen.Player) {
      douyuLoggedIn = !runCatching { appState.repo.getDouyuCookie() }.getOrNull().isNullOrBlank()
    }
  }

  if (showBilibiliLoginDialog) {
    BilibiliLoginDialog(
      repo = appState.repo,
      onDismissRequest = { showBilibiliLoginDialog = false },
      onLoginSuccess = {
        scope.launch {
          bilibiliLoggedIn = !runCatching { appState.repo.getBilibiliCookie() }.getOrNull().isNullOrBlank()
        }
      },
    )
  }

  if (showDouyuLoginDialog) {
    DouyuLoginDialog(
      repo = appState.repo,
      onDismissRequest = { showDouyuLoginDialog = false },
      onLoginSuccess = {
        scope.launch {
          douyuLoggedIn = !runCatching { appState.repo.getDouyuCookie() }.getOrNull().isNullOrBlank()
        }
      },
    )
  }

  if (isTv) {
    TvRootLayout(
      appState = appState,
      updateSession = updateSession,
      bilibiliLoggedIn = bilibiliLoggedIn,
      onOpenBilibiliLogin = { showBilibiliLoginDialog = true },
      onLogoutBilibili = {
        scope.launch {
          appState.repo.clearBilibiliCookie()
          bilibiliLoggedIn = false
        }
      },
      douyuLoggedIn = douyuLoggedIn,
      onOpenDouyuLogin = { showDouyuLoginDialog = true },
      onLogoutDouyu = {
        scope.launch {
          appState.repo.clearDouyuCookie()
          douyuLoggedIn = false
        }
      },
    )
    return
  }

  MobileRootLayout(
    appState = appState,
    updateSession = updateSession,
    bilibiliLoggedIn = bilibiliLoggedIn,
    onOpenBilibiliLogin = { showBilibiliLoginDialog = true },
    onLogoutBilibili = {
      scope.launch {
        appState.repo.clearBilibiliCookie()
        bilibiliLoggedIn = false
      }
    },
    douyuLoggedIn = douyuLoggedIn,
    onOpenDouyuLogin = { showDouyuLoginDialog = true },
    onLogoutDouyu = {
      scope.launch {
        appState.repo.clearDouyuCookie()
        douyuLoggedIn = false
      }
    },
  )
}

@Composable
private fun TvRootLayout(
  appState: AppState,
  updateSession: AppUpdateSession,
  bilibiliLoggedIn: Boolean,
  onOpenBilibiliLogin: () -> Unit,
  onLogoutBilibili: () -> Unit,
  douyuLoggedIn: Boolean,
  onOpenDouyuLogin: () -> Unit,
  onLogoutDouyu: () -> Unit,
) {
  // On TV, PlayerScreen is always 100% immersive full-bleed without sidebars.
  if (appState.currentScreen == Screen.Player) {
    PlayerScreen(
      modifier = Modifier.fillMaxSize(),
      appState = appState,
      streamer = appState.currentStreamer,
      bilibiliLoggedIn = bilibiliLoggedIn,
      douyuLoggedIn = douyuLoggedIn,
      onOpenBilibiliLogin = onOpenBilibiliLogin,
      onOpenDouyuLogin = onOpenDouyuLogin,
    )
    return
  }

  // Held as a State object and read only inside tiny child scopes / callbacks, so rail focus toggles
  // never recompose this root (and therefore never touch the content screens).
  val railFocusState = remember { mutableStateOf(false) }
  var focusRailSignal by remember { mutableIntStateOf(1) }
  var exitConfirmPending by remember { mutableStateOf(false) }

  LaunchedEffect(exitConfirmPending) {
    if (exitConfirmPending) {
      delay(2_200L)
      exitConfirmPending = false
    }
  }

  TvRootBackHandler(
    railFocusState = railFocusState,
    isHome = appState.currentScreen == Screen.Home,
    exitConfirmPending = exitConfirmPending,
    onFocusRail = { focusRailSignal += 1 },
    onOpenHome = appState::openHome,
    onExitPending = { exitConfirmPending = true },
  )

  val liveFollowedCount = appState.followedStreamers.count { it.isLive }
  val palette = MaterialTheme.catTv
  val railScrimBrush = remember(palette) {
    Brush.horizontalGradient(
      colors = listOf(
        palette.canvas.copy(alpha = 0.94f),
        palette.canvas.copy(alpha = 0.70f),
        Color.Transparent,
      ),
    )
  }

  val overscanModifier = if (appState.tvOverscanSafeArea) {
    Modifier.padding(horizontal = 24.dp, vertical = 16.dp)
  } else {
    Modifier
  }

  Box(modifier = Modifier.fillMaxSize().then(overscanModifier)) {
    // Content is always laid out after the collapsed rail width, so expanding the rail is a pure overlay (no relayout).
    Box(
      modifier = Modifier
        .fillMaxSize()
        .padding(start = TvRailCollapsedWidth),
    ) {
      AnimatedContent(
        targetState = appState.currentScreen,
        transitionSpec = {
          fadeIn(animationSpec = tween(160)).togetherWith(fadeOut(animationSpec = tween(110)))
        },
        label = "tvScreen",
        modifier = Modifier.fillMaxSize(),
      ) { screen ->
        when (screen) {
          Screen.Home -> HomeScreen(
            modifier = Modifier.fillMaxSize(),
            appState = appState,
          )
          Screen.Platform -> PlatformScreen(
            modifier = Modifier.fillMaxSize(),
            appState = appState,
            bilibiliLoggedIn = bilibiliLoggedIn,
            onOpenBilibiliLogin = onOpenBilibiliLogin,
            onLogoutBilibili = onLogoutBilibili,
            douyuLoggedIn = douyuLoggedIn,
            onOpenDouyuLogin = onOpenDouyuLogin,
            onLogoutDouyu = onLogoutDouyu,
          )
          Screen.Search -> SearchScreen(
            modifier = Modifier.fillMaxSize(),
            appState = appState,
          )
          Screen.Sync -> SyncScreen(
            modifier = Modifier.fillMaxSize(),
            appState = appState,
          )
          Screen.Settings -> SettingsScreen(
            modifier = Modifier.fillMaxSize(),
            appState = appState,
            updateSession = updateSession,
          )
          Screen.Player -> Unit
        }
      }
    }

    // Soft cinematic scrim behind the expanded rail so labels stay legible over artwork.
    TvRailScrim(visibleState = railFocusState, brush = railScrimBrush)

    TvNavigationRail(
      currentScreen = appState.currentScreen,
      selectedPlatform = appState.selectedPlatform,
      liveFollowedCount = liveFollowedCount,
      switchingLoading = appState.platformSwitchLoading,
      focusActiveItemSignal = focusRailSignal,
      onRailFocusChanged = { if (railFocusState.value != it) railFocusState.value = it },
      onHomeClick = appState::openHome,
      onPlatformClick = appState::selectPlatform,
      onSearchClick = appState::openSearch,
      onSyncClick = appState::openSync,
      onSettingsClick = appState::openSettings,
      hasUpdate = updateSession.hasAvailableUpdate,
      modifier = Modifier.align(Alignment.CenterStart),
    )

    val startupRelease = updateSession.startupBannerRelease
    AnimatedVisibility(
      visible = startupRelease != null && appState.currentScreen != Screen.Settings && !exitConfirmPending,
      enter = fadeIn(tween(180)),
      exit = fadeOut(tween(180)),
      modifier = Modifier
        .align(Alignment.BottomEnd)
        .padding(end = 30.dp, bottom = 28.dp),
    ) {
      if (startupRelease != null) {
        Row(
          modifier = Modifier
            .background(Color(0xE8121722), RoundedCornerShape(999.dp))
            .padding(horizontal = 18.dp, vertical = 11.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          Icon(
            imageVector = Icons.Default.SystemUpdate,
            contentDescription = null,
            tint = palette.accent,
            modifier = Modifier.size(18.dp),
          )
          Text(
            text = "发现新版本 ${startupRelease.tagName} · 可前往「设置」更新",
            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
            color = Color.White,
          )
        }
      }
    }

    AnimatedVisibility(
      visible = exitConfirmPending,
      enter = fadeIn(tween(150)),
      exit = fadeOut(tween(150)),
      modifier = Modifier
        .align(Alignment.BottomCenter)
        .padding(bottom = 32.dp),
    ) {
      Surface(
        shape = RoundedCornerShape(999.dp),
        color = Color.Black.copy(alpha = 0.85f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)),
        shadowElevation = 12.dp,
      ) {
        Text(
          text = "再按一次返回键退出 CatTV",
          style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
          color = Color.White,
          modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
        )
      }
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MobileRootLayout(
  appState: AppState,
  updateSession: AppUpdateSession,
  bilibiliLoggedIn: Boolean,
  onOpenBilibiliLogin: () -> Unit,
  onLogoutBilibili: () -> Unit,
  douyuLoggedIn: Boolean,
  onOpenDouyuLogin: () -> Unit,
  onLogoutDouyu: () -> Unit,
) {
  var dockHasFocus by remember { mutableStateOf(false) }
  var requestHomeDockFocusSignal by remember { mutableIntStateOf(0) }
  val isHubScreen = appState.currentScreen == Screen.Home || appState.currentScreen == Screen.Platform
  PlatformBackHandler(enabled = !isHubScreen || !dockHasFocus) {
    if (isHubScreen && appState.currentScreen == Screen.Platform) {
      appState.back()
    } else if (isHubScreen) {
      requestHomeDockFocusSignal += 1
    } else {
      appState.back()
    }
  }
  val simpleModeEnabled = appState.subscribedPartitions.any { it.platform == appState.selectedPlatform }

  Scaffold(
    modifier = Modifier.fillMaxSize(),
    contentWindowInsets = if (appState.currentScreen == Screen.Player) WindowInsets(0) else ScaffoldDefaults.contentWindowInsets,
    topBar = {
      when (appState.currentScreen) {
        Screen.Player -> Unit
        Screen.Search -> {
          CenterAlignedTopAppBar(
            title = { Text(text = "搜索") },
            navigationIcon = {
              IconButton(onClick = { appState.back() }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
              }
            },
            actions = {
              SimpleModeToggleIcon(
                enabled = simpleModeEnabled,
                selected = appState.simpleModeForSelectedPlatform,
                onClick = appState::toggleSimpleModeForSelectedPlatform,
              )
            },
            colors = TopAppBarDefaults.centerAlignedTopAppBarColors(
              containerColor = Color.Transparent,
              scrolledContainerColor = Color.Transparent,
            ),
          )
        }
        Screen.Sync -> {
          CenterAlignedTopAppBar(
            title = { Text(text = "数据同步") },
            navigationIcon = {
              IconButton(onClick = { appState.back() }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
              }
            },
            colors = TopAppBarDefaults.centerAlignedTopAppBarColors(
              containerColor = Color.Transparent,
              scrolledContainerColor = Color.Transparent,
            ),
          )
        }
        Screen.Settings -> {
          CenterAlignedTopAppBar(
            title = { Text(text = "设置") },
            navigationIcon = {
              IconButton(onClick = { appState.back() }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
              }
            },
            colors = TopAppBarDefaults.centerAlignedTopAppBarColors(
              containerColor = Color.Transparent,
              scrolledContainerColor = Color.Transparent,
            ),
          )
        }
        else -> {
          val showPlatformAuth = appState.currentScreen == Screen.Platform &&
            (appState.selectedPlatform == Platform.Bilibili || appState.selectedPlatform == Platform.Douyu)
          val platformLoggedIn = when (appState.selectedPlatform) {
            Platform.Bilibili -> bilibiliLoggedIn
            Platform.Douyu -> douyuLoggedIn
            else -> false
          }
          HubTopBar(
            title = if (appState.currentScreen == Screen.Home) "关注列表" else appState.selectedPlatform.title,
            onSearchClick = appState::openSearch,
            onSyncClick = appState::openSync,
            onSettingsClick = appState::openSettings,
            hasUpdate = updateSession.hasAvailableUpdate,
            simpleMode = appState.simpleModeForSelectedPlatform,
            onSimpleModeToggle = appState::toggleSimpleModeForSelectedPlatform,
            simpleModeEnabled = simpleModeEnabled,
            showBilibiliLogin = showPlatformAuth,
            bilibiliLoggedIn = platformLoggedIn,
            onBilibiliLoginClick = if (appState.selectedPlatform == Platform.Douyu) onOpenDouyuLogin else onOpenBilibiliLogin,
            onBilibiliLogoutClick = if (appState.selectedPlatform == Platform.Douyu) onLogoutDouyu else onLogoutBilibili,
            showThemeToggle = appState.currentScreen == Screen.Home,
            onThemeToggle = appState::toggleDayNight,
            showSearch = appState.currentScreen != Screen.Home,
            showSync = appState.currentScreen == Screen.Home,
          )
        }
      }
    },
    bottomBar = {
      if (
        appState.currentScreen != Screen.Sync &&
        appState.currentScreen != Screen.Settings &&
        !(appState.currentScreen == Screen.Player && appState.playerFullscreen)
      ) {
        PlatformBottomBar(
          selectedScreen = appState.dockSelectedScreen,
          selectedPlatform = appState.selectedPlatform,
          onHomeClick = appState::openHome,
          onPlatformClick = appState::selectPlatform,
          switchingLoading = appState.platformSwitchLoading,
          requestHomeFocusSignal = requestHomeDockFocusSignal,
          onDockFocusChanged = { dockHasFocus = it },
        )
      }
    },
  ) { padding ->
    AnimatedContent(
      targetState = appState.currentScreen,
      transitionSpec = {
        val enteringPlayer = targetState == Screen.Player && initialState != Screen.Player
        val leavingPlayer = initialState == Screen.Player && targetState != Screen.Player
        when {
          enteringPlayer -> (slideInHorizontally(animationSpec = tween(240)) { it / 6 } + fadeIn(animationSpec = tween(240)))
            .togetherWith(fadeOut(animationSpec = tween(120)))
          leavingPlayer -> fadeIn(animationSpec = tween(120))
            .togetherWith(slideOutHorizontally(animationSpec = tween(240)) { it / 6 } + fadeOut(animationSpec = tween(240)))
          else -> fadeIn(animationSpec = tween(140)).togetherWith(fadeOut(animationSpec = tween(140)))
        }
      },
      label = "screen",
      modifier = Modifier.fillMaxSize(),
    ) { screen ->
      when (screen) {
        Screen.Home -> HomeScreen(
          modifier = Modifier.padding(padding),
          appState = appState,
        )
        Screen.Platform -> PlatformScreen(
          modifier = Modifier.padding(padding),
          appState = appState,
          bilibiliLoggedIn = bilibiliLoggedIn,
          onOpenBilibiliLogin = onOpenBilibiliLogin,
          onLogoutBilibili = onLogoutBilibili,
          douyuLoggedIn = douyuLoggedIn,
          onOpenDouyuLogin = onOpenDouyuLogin,
          onLogoutDouyu = onLogoutDouyu,
        )
        Screen.Player -> PlayerScreen(
          modifier = Modifier.padding(padding),
          appState = appState,
          streamer = appState.currentStreamer,
          bilibiliLoggedIn = bilibiliLoggedIn,
          douyuLoggedIn = douyuLoggedIn,
          onOpenBilibiliLogin = onOpenBilibiliLogin,
          onOpenDouyuLogin = onOpenDouyuLogin,
        )
        Screen.Search -> SearchScreen(
          modifier = Modifier.padding(padding),
          appState = appState,
        )
        Screen.Sync -> SyncScreen(
          modifier = Modifier.padding(padding),
          appState = appState,
        )
        Screen.Settings -> SettingsScreen(
          modifier = Modifier.padding(padding),
          appState = appState,
          updateSession = updateSession,
        )
      }
    }

    val mobileStartupRelease = updateSession.startupBannerRelease
    if (mobileStartupRelease != null && appState.currentScreen != Screen.Settings && appState.currentScreen != Screen.Player) {
      Box(
        modifier = Modifier
          .fillMaxSize()
          .padding(padding)
          .padding(horizontal = 16.dp, vertical = 14.dp),
        contentAlignment = Alignment.BottomCenter,
      ) {
        Row(
          modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(Color(0xEB121722))
            .clickable {
              updateSession.dismissStartupBanner()
              appState.openSettings()
            }
            .padding(horizontal = 16.dp, vertical = 10.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Icon(
            imageVector = Icons.Default.SystemUpdate,
            contentDescription = null,
            tint = MaterialTheme.catTv.accent,
            modifier = Modifier.size(17.dp),
          )
          Text(
            text = "发现新版本 ${mobileStartupRelease.tagName} · 点此前往设置更新",
            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold),
            color = Color.White,
          )
        }
      }
    }
  }
}

@Composable
private fun HubTopBar(
  title: String,
  onSearchClick: () -> Unit,
  onSyncClick: () -> Unit,
  onSettingsClick: () -> Unit,
  hasUpdate: Boolean,
  simpleMode: Boolean,
  onSimpleModeToggle: () -> Unit,
  simpleModeEnabled: Boolean,
  showBilibiliLogin: Boolean,
  bilibiliLoggedIn: Boolean,
  onBilibiliLoginClick: () -> Unit,
  onBilibiliLogoutClick: () -> Unit,
  showThemeToggle: Boolean,
  onThemeToggle: () -> Unit,
  showSearch: Boolean,
  showSync: Boolean,
  modifier: Modifier = Modifier,
) {
  val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
  Surface(
    modifier = modifier.statusBarsPadding(),
    color = Color.Transparent,
    tonalElevation = 0.dp,
    shadowElevation = 0.dp,
  ) {
    Row(
      modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 10.dp, bottom = 5.dp),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Text(
        text = title,
        color = MaterialTheme.colorScheme.primary,
        style = MaterialTheme.typography.titleLarge.copy(
          fontWeight = FontWeight.Black,
          fontStyle = FontStyle.Italic,
        ),
        modifier = Modifier.padding(top = 4.dp),
      )

      if (showSearch) {
        Surface(
          modifier = Modifier
            .weight(1f)
            .height(44.dp)
            .tvFocusRing(RoundedCornerShape(999.dp))
            .clip(RoundedCornerShape(999.dp))
            .clickable { onSearchClick() },
          color = MaterialTheme.colorScheme.surface.copy(alpha = 0.55f),
          tonalElevation = 0.dp,
          shadowElevation = 0.dp,
          border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.22f)),
        ) {
          Row(modifier = Modifier.padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(
              imageVector = Icons.Default.Search,
              contentDescription = "搜索",
              tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
              modifier = Modifier.padding(top = 12.dp),
            )
            Text(
              text = "搜索直播、主播",
              color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.55f),
              style = MaterialTheme.typography.bodyMedium,
              modifier = Modifier.padding(top = 12.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
          }
        }
      } else {
        Spacer(modifier = Modifier.weight(1f))
      }

      if (showSync) {
        IconButton(onClick = onSyncClick) {
          Icon(
            imageVector = Icons.Default.Devices,
            contentDescription = "数据同步",
            tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
          )
        }
        IconButton(onClick = onSettingsClick) {
          Box {
            Icon(
              imageVector = Icons.Default.Settings,
              contentDescription = "设置",
              tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
            )
            if (hasUpdate) {
              Box(
                modifier = Modifier
                  .align(Alignment.TopEnd)
                  .offset(x = 2.dp, y = (-2).dp)
                  .size(7.dp)
                  .background(MaterialTheme.catTv.live, CircleShape),
              )
            }
          }
        }
      }

      if (showThemeToggle) {
        IconButton(onClick = onThemeToggle) {
          Icon(
            imageVector = if (isDark) Icons.Default.LightMode else Icons.Default.DarkMode,
            contentDescription = "日夜模式",
            tint = if (isDark) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
          )
        }
      } else {
        if (showBilibiliLogin) {
          IconButton(
            onClick = if (bilibiliLoggedIn) onBilibiliLogoutClick else onBilibiliLoginClick,
          ) {
            Icon(
              imageVector = if (bilibiliLoggedIn) Icons.AutoMirrored.Filled.Logout else Icons.Default.AccountCircle,
              contentDescription = if (bilibiliLoggedIn) "退出登录" else "登录",
              tint = if (bilibiliLoggedIn) {
                MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
              } else {
                MaterialTheme.colorScheme.primary
              },
            )
          }
        }
        SimpleModeToggleIcon(
          enabled = simpleModeEnabled,
          selected = simpleMode,
          onClick = onSimpleModeToggle,
        )
      }
    }
  }
}

@Composable
private fun SimpleModeToggleIcon(
  enabled: Boolean,
  selected: Boolean,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val tint = when {
    !enabled -> Color(0xFF9CA3AF)
    selected -> MaterialTheme.colorScheme.primary
    else -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
  }
  IconButton(
    onClick = onClick,
    enabled = enabled,
    modifier = modifier,
  ) {
    Icon(
      imageVector = Icons.Default.Apps,
      contentDescription = "简易模式",
      tint = tint,
    )
  }
}

/** Scrim drawn only while the rail is expanded or fading; its alpha animation recomposes only this tiny node. */
@Composable
private fun TvRootBackHandler(
  railFocusState: State<Boolean>,
  isHome: Boolean,
  exitConfirmPending: Boolean,
  onFocusRail: () -> Unit,
  onOpenHome: () -> Unit,
  onExitPending: () -> Unit,
) {
  // Intercept Back unless exitConfirmPending is already true on the Home rail item (allowing system exit on second press).
  val interceptBack = !(isHome && railFocusState.value && exitConfirmPending)
  PlatformBackHandler(enabled = interceptBack) {
    when {
      !railFocusState.value -> onFocusRail()
      !isHome -> {
        onOpenHome()
        onFocusRail()
      }
      else -> onExitPending()
    }
  }
}

@Composable
private fun TvRailScrim(visibleState: State<Boolean>, brush: Brush) {
  val visible = visibleState.value
  val alpha = animateFloatAsState(
    targetValue = if (visible) 1f else 0f,
    animationSpec = tween(durationMillis = 200),
    label = "railScrim",
  )
  if (!visible && alpha.value <= 0.01f) return
  Box(
    modifier = Modifier
      .fillMaxHeight()
      .width(560.dp)
      .graphicsLayer { this.alpha = alpha.value; compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.ModulateAlpha }
      .background(brush),
  )
}
