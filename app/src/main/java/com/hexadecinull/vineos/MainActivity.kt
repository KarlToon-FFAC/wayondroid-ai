package com.hexadecinull.vineos

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ScaffoldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.navigation.NavController
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.hexadecinull.vineos.data.models.VMStatus
import com.hexadecinull.vineos.domain.shortcuts.ShortcutLauncher
import com.hexadecinull.vineos.domain.shortcuts.ShortcutTarget
import com.hexadecinull.vineos.input.VolumeKeyShortcut
import com.hexadecinull.vineos.pip.LocalPipRequester
import com.hexadecinull.vineos.pip.PictureInPictureHelper.EnterResult
import com.hexadecinull.vineos.pip.PipController
import com.hexadecinull.vineos.pip.PipEvent
import com.hexadecinull.vineos.pip.PipPhase
import com.hexadecinull.vineos.pip.PipRequester
import com.hexadecinull.vineos.pip.PipStateMachine
import com.hexadecinull.vineos.ui.GuestKeys
import com.hexadecinull.vineos.ui.navigation.Screen
import com.hexadecinull.vineos.ui.navigation.bottomNavItems
import com.hexadecinull.vineos.ui.screens.AboutScreen
import com.hexadecinull.vineos.ui.screens.AppSettings
import com.hexadecinull.vineos.ui.screens.AppShortcutsScreen
import com.hexadecinull.vineos.ui.screens.CreateInstanceScreen
import com.hexadecinull.vineos.ui.screens.HomeScreen
import com.hexadecinull.vineos.ui.screens.InstanceDetailScreen
import com.hexadecinull.vineos.ui.screens.LicenseDetailScreen
import com.hexadecinull.vineos.ui.screens.LicensesScreen
import com.hexadecinull.vineos.ui.screens.ROMDetailScreen
import com.hexadecinull.vineos.ui.screens.ROMsScreen
import com.hexadecinull.vineos.ui.screens.SettingsScreen
import com.hexadecinull.vineos.ui.screens.VMDisplayScreen
import com.hexadecinull.vineos.ui.theme.WayondroidTheme
import com.hexadecinull.vineos.ui.viewmodel.AboutViewModel
import com.hexadecinull.vineos.ui.viewmodel.AppUpdateViewModel
import com.hexadecinull.vineos.ui.viewmodel.HomeViewModel
import com.hexadecinull.vineos.ui.viewmodel.ROMsViewModel
import com.hexadecinull.vineos.ui.viewmodel.SettingsViewModel
import com.hexadecinull.vineos.ui.viewmodel.ShizukuViewModel
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.launch

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    @Inject lateinit var shortcutLauncher: ShortcutLauncher

    private var pendingRoute by mutableStateOf<String?>(null)

    // Guest display floating window (Picture-in-Picture), requested from the three-finger controls
    private var pipPhase by mutableStateOf(PipPhase.FULLSCREEN)
    private var lastGuestSize: Pair<Int, Int>? = null
    private var lastSourceRect: Rect? = null

    private fun onPipEvent(event: PipEvent, visible: Boolean = true) {
        pipPhase = PipStateMachine.reduce(pipPhase, event, visible)
    }

    private val pipRequester = object : PipRequester {
        override val phase: PipPhase get() = pipPhase

        override fun enter(guestWidth: Int, guestHeight: Int, sourceRect: Rect?): EnterResult {
            lastGuestSize = guestWidth to guestHeight
            lastSourceRect = sourceRect?.let { Rect(it) }
            onPipEvent(PipEvent.ENTER_REQUESTED)
            val result = PipController.enter(this@MainActivity, guestWidth, guestHeight, sourceRect)
            if (result != EnterResult.ENTERED) onPipEvent(PipEvent.ENTER_FAILED)
            return result
        }

        override fun updateGuestSize(guestWidth: Int, guestHeight: Int, sourceRect: Rect?) {
            lastGuestSize = guestWidth to guestHeight
            lastSourceRect = sourceRect?.let { Rect(it) }
            if (pipPhase == PipPhase.IN_PIP || pipPhase == PipPhase.ENTERING) {
                PipController.updateParams(this@MainActivity, guestWidth, guestHeight, sourceRect)
            }
        }

        override fun openPipSettings() = PipController.openPipSettings(this@MainActivity)
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (isInPictureInPictureMode) {
            onPipEvent(PipEvent.MODE_ENTERED)
            lastGuestSize?.let { (w, h) -> PipController.updateParams(this, w, h, lastSourceRect) }
        } else {
            // Still STARTED when the user expands the window back to fullscreen; already stopping when it was closed
            val visible = lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && !isFinishing
            onPipEvent(PipEvent.MODE_EXITED, visible)
        }
    }

    override fun onStop() {
        super.onStop()
        // A PiP window that is still open keeps its state even if the activity is stopped (e.g. screen off)
        if (!isInPictureInPictureMode) onPipEvent(PipEvent.STOPPED)
    }

    override fun onStart() {
        super.onStart()
        if (isInPictureInPictureMode) onPipEvent(PipEvent.MODE_ENTERED) else onPipEvent(PipEvent.STARTED)
    }

    // Volume Up + Volume Down together toggles the AgentOS voice session, on host screens and the guest display alike
    private val volumeShortcut by lazy { VolumeKeyShortcut(this) }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        volumeShortcut.onKeyEvent(event) || GuestKeys.handler?.invoke(event) == true || super.dispatchKeyEvent(event)

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) volumeShortcut.reset()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) handleShortcutIntent(intent)
        setContent {
            val settingsVm: SettingsViewModel = hiltViewModel()
            val settings by settingsVm.settings.collectAsStateWithLifecycle()

            LaunchedEffect(settings.dualVolumeVoiceShortcut) {
                volumeShortcut.enabled = settings.dualVolumeVoiceShortcut
            }

            LaunchedEffect(settings.keepScreenOn) {
                if (settings.keepScreenOn) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }

            WayondroidTheme(dynamicColor = settings.dynamicColor) {
                CompositionLocalProvider(LocalPipRequester provides pipRequester) {
                    WayondroidApp(
                        settings = settings,
                        onSettingsChange = { settingsVm.update(it) },
                        pendingRoute = pendingRoute,
                        onRouteHandled = { pendingRoute = null },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShortcutIntent(intent)
    }

    // A tap on a home-screen shortcut: start the instance, open the app in it, and show the guest screen
    private fun handleShortcutIntent(intent: Intent?) {
        if (intent?.action != ShortcutTarget.ACTION_LAUNCH_APP) return
        val target = ShortcutTarget.fromExtras(
            intent.getStringExtra(ShortcutTarget.EXTRA_INSTANCE_ID),
            intent.getStringExtra(ShortcutTarget.EXTRA_PACKAGE),
        ) ?: return
        lifecycleScope.launch {
            val route = shortcutLauncher.prepare(target)
            if (route != null) {
                pendingRoute = route
            } else {
                Toast.makeText(this@MainActivity, "That instance no longer exists", Toast.LENGTH_LONG).show()
            }
        }
    }
}

@Composable
fun WayondroidApp(settings: AppSettings, onSettingsChange: (AppSettings) -> Unit, pendingRoute: String?, onRouteHandled: () -> Unit) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    // The guest screen draws edge to edge, so the Scaffold must not reserve space for the system bars there
    val immersive = backStackEntry?.destination?.route == Screen.VMDisplay.route

    LaunchedEffect(pendingRoute) {
        val route = pendingRoute ?: return@LaunchedEffect
        navController.navigate(route) { launchSingleTop = true }
        onRouteHandled()
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        contentWindowInsets = if (immersive) WindowInsets(0, 0, 0, 0) else ScaffoldDefaults.contentWindowInsets,
        bottomBar = { VineBottomNavBar(navController) },
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = Screen.Home.route,
            // Each destination owns a Scaffold+TopAppBar that already consumes its own status/nav-bar insets; without consumeWindowInsets those get reserved a second time here, which is the empty gap at the top of every screen
            modifier = Modifier
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding),
            enterTransition = { fadeIn() + slideInHorizontally { it / 8 } },
            exitTransition = { fadeOut() },
            popEnterTransition = { fadeIn() },
            popExitTransition = { fadeOut() + slideOutHorizontally { it / 8 } },
        ) {
            composable(Screen.Home.route) {
                val vm: HomeViewModel = hiltViewModel()
                val uiState by vm.uiState.collectAsStateWithLifecycle()
                val apkDialogState by vm.apkDialogState.collectAsStateWithLifecycle()
                HomeScreen(
                    instances = uiState.instances,
                    onLaunchInstance = { instance ->
                        vm.launchInstance(instance)
                        navController.navigate(Screen.VMDisplay.createRoute(instance.id))
                    },
                    onPauseInstance = vm::pauseInstance,
                    onResumeInstance = { instance ->
                        vm.resumeInstance(instance)
                        navController.navigate(Screen.VMDisplay.createRoute(instance.id))
                    },
                    onStopInstance = vm::stopInstance,
                    onCardClick = { instance ->
                        when (instance.status) {
                            VMStatus.RUNNING -> navController.navigate(Screen.VMDisplay.createRoute(instance.id))
                            VMStatus.PAUSED -> {
                                vm.resumeInstance(instance)
                                navController.navigate(Screen.VMDisplay.createRoute(instance.id))
                            }
                            else -> navController.navigate(Screen.InstanceDetail.createRoute(instance.id))
                        }
                    },
                    onInstanceDetail = { navController.navigate(Screen.InstanceDetail.createRoute(it.id)) },
                    onDeleteInstance = vm::deleteInstance,
                    onCreateInstance = { navController.navigate(Screen.ROMs.route) },
                    apkQueues = uiState.apkQueues,
                    apkDialogState = apkDialogState,
                    snackbarMessage = uiState.snackbarMessage,
                    onSnackbarShown = vm::clearSnackbar,
                    onOpenApkDialog = vm::openApkDialog,
                    onDismissApkDialog = vm::dismissApkDialog,
                    onPickApks = vm::onApkUrisSelected,
                    onRemoveSelectedApk = vm::removeSelectedApk,
                    onConfirmInstallOrEnqueue = vm::confirmInstallOrEnqueue,
                    onRemoveQueuedEntry = vm::removeQueuedEntry,
                    onRetryFailedEntry = vm::retryFailedEntry,
                    onClearFinishedQueue = vm::clearFinishedQueue,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            composable(Screen.ROMs.route) {
                val vm: ROMsViewModel = hiltViewModel()
                val uiState by vm.uiState.collectAsStateWithLifecycle()
                val importError by vm.importError.collectAsStateWithLifecycle()
                ROMsScreen(
                    roms = uiState.roms,
                    downloadProgress = uiState.downloadProgress,
                    onDownloadROM = vm::download,
                    onDeleteROM = vm::delete,
                    onROMDetail = { navController.navigate(Screen.ROMDetail.createRoute(it.id)) },
                    onImportRom = vm::importLocalRom,
                    importError = importError,
                    onImportErrorShown = vm::clearImportError,
                    isLoading = uiState.isLoading,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            composable(Screen.Settings.route) {
                val context = LocalContext.current
                val shizukuVm: ShizukuViewModel = hiltViewModel()
                val shizukuStatus by shizukuVm.status.collectAsStateWithLifecycle()
                val probeState by shizukuVm.probeState.collectAsStateWithLifecycle()
                val updateVm: AppUpdateViewModel = hiltViewModel()
                val updateUiState by updateVm.uiState.collectAsStateWithLifecycle()
                LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
                    updateVm.refreshEnvironment()
                }
                SettingsScreen(
                    settings = settings,
                    onSettingsChange = onSettingsChange,
                    onAboutClick = { navController.navigate(Screen.About.route) },
                    onOpenShortcuts = { navController.navigate(Screen.AppShortcuts.route) },
                    shizukuStatus = shizukuStatus,
                    onRequestShizukuPermission = shizukuVm::requestPermission,
                    probeState = probeState,
                    onRunProbe = shizukuVm::runProbe,
                    updateUiState = updateUiState,
                    onCheckUpdate = updateVm::checkForUpdate,
                    onDownloadHostUpdate = updateVm::startHostDownload,
                    onCancelHostDownload = updateVm::cancelHostDownload,
                    onInstallOrRequestPermission = { updateVm.launchInstallOrPermission(context) },
                    onSyncGuestAgentOs = updateVm::syncGuestAgentOs,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            composable(Screen.AppShortcuts.route) {
                AppShortcutsScreen(
                    onBack = { navController.popBackStack() },
                    modifier = Modifier.fillMaxSize(),
                )
            }

            composable(Screen.About.route) {
                val vm: AboutViewModel = hiltViewModel()
                AboutScreen(
                    sections = vm.sections,
                    onBack = { navController.popBackStack() },
                    onLicenses = { navController.navigate(Screen.Licenses.route) },
                    modifier = Modifier.fillMaxSize(),
                )
            }

            composable(Screen.Licenses.route) {
                LicensesScreen(
                    onBack = { navController.popBackStack() },
                    onLibraryClick = { navController.navigate(Screen.LicenseDetail.createRoute(it)) },
                    modifier = Modifier.fillMaxSize(),
                )
            }

            composable(Screen.LicenseDetail.route) { back ->
                val index = back.arguments?.getString("libraryIndex")?.toIntOrNull() ?: return@composable
                LicenseDetailScreen(
                    libraryIndex = index,
                    onBack = { navController.popBackStack() },
                    modifier = Modifier.fillMaxSize(),
                )
            }

            // Full-screen, no bottom bar: direct view into the running guest
            composable(Screen.VMDisplay.route) { back ->
                val id = back.arguments?.getString("instanceId") ?: return@composable
                VMDisplayScreen(
                    instanceId = id,
                    onBack = { navController.popBackStack() },
                    modifier = Modifier.fillMaxSize(),
                )
            }

            composable(Screen.InstanceDetail.route) { back ->
                val id = back.arguments?.getString("instanceId") ?: return@composable
                InstanceDetailScreen(
                    instanceId = id,
                    onBack = { navController.popBackStack() },
                    onLaunch = { navController.navigate(Screen.VMDisplay.createRoute(it)) },
                    onDeleted = { navController.popBackStack() },
                    modifier = Modifier.fillMaxSize(),
                )
            }

            composable(Screen.ROMDetail.route) { back ->
                val id = back.arguments?.getString("romId") ?: return@composable
                ROMDetailScreen(
                    romId = id,
                    onBack = { navController.popBackStack() },
                    onCreateInstance = { navController.navigate(Screen.CreateInstance.createRoute(it)) },
                    modifier = Modifier.fillMaxSize(),
                )
            }

            composable(Screen.CreateInstance.route) { back ->
                val id = back.arguments?.getString("romId") ?: return@composable
                CreateInstanceScreen(
                    romId = id,
                    onBack = { navController.popBackStack() },
                    onCreated = {
                        navController.navigate(Screen.Home.route) {
                            popUpTo(Screen.Home.route) { inclusive = true }
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

@Composable
private fun VineBottomNavBar(navController: NavController) {
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val current = navBackStackEntry?.destination

    // Only shown on the three bottom-nav destinations
    val showBar = bottomNavItems.any { item ->
        current?.hierarchy?.any { it.route == item.screen.route } == true
    }
    if (!showBar) return

    NavigationBar {
        bottomNavItems.forEach { item ->
            val selected = current?.hierarchy?.any { it.route == item.screen.route } == true
            NavigationBarItem(
                icon = { Icon(if (selected) item.selectedIcon else item.unselectedIcon, item.label) },
                label = { Text(item.label) },
                selected = selected,
                onClick = {
                    navController.navigate(item.screen.route) {
                        popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                        launchSingleTop = true
                        restoreState = true
                    }
                },
            )
        }
    }
}
