package com.hexadecinull.vineos.ui.screens

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ActivityInfo
import android.graphics.Rect
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewTreeObserver
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.PictureInPictureAlt
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Square
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.hexadecinull.vineos.data.models.NavButtonsMode
import com.hexadecinull.vineos.data.models.ScreenFit
import com.hexadecinull.vineos.data.models.VMStatus
import com.hexadecinull.vineos.domain.ClipboardStation
import com.hexadecinull.vineos.domain.GuestClipboard
import com.hexadecinull.vineos.helper.GuestProtocol
import com.hexadecinull.vineos.helper.TouchPoint
import com.hexadecinull.vineos.pip.GuestChrome
import com.hexadecinull.vineos.pip.LocalPipRequester
import com.hexadecinull.vineos.pip.PictureInPictureHelper
import com.hexadecinull.vineos.pip.PictureInPictureHelper.EnterResult
import com.hexadecinull.vineos.pip.PipPrompt
import com.hexadecinull.vineos.ui.GuestKeys
import com.hexadecinull.vineos.ui.viewmodel.VMDisplayViewModel
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val CONTROLS_TIMEOUT_MS = 4000L
private const val CLIPBOARD_FOCUS_TIMEOUT_MS = 1500L

@Composable
fun VMDisplayScreen(instanceId: String, onBack: () -> Unit, modifier: Modifier = Modifier, vm: VMDisplayViewModel = hiltViewModel()) {
    val navButtons by vm.navButtons.collectAsStateWithLifecycle()
    val screenFit by vm.screenFit.collectAsStateWithLifecycle()
    val avoidCutout by vm.avoidCutout.collectAsStateWithLifecycle()

    ImmersiveEffect(lockPortrait = screenFit == ScreenFit.FILL)

    // Floating window (Picture-in-Picture) from the three-finger controls
    val pip = LocalPipRequester.current
    val inPip = pip?.hidesChrome == true
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val view = LocalView.current
    val activity = view.context.findActivity()
    val clipboardAvailable = !inPip && vm.status == VMStatus.RUNNING && activity != null
    val clipboardScope = rememberCoroutineScope()
    val station = remember(view.context, instanceId) { ClipboardStation(view.context, instanceId) }
    var stationLoadRequest by remember(station) { mutableStateOf(0) }
    var stationLoaded by remember(station) { mutableStateOf<Boolean?>(null) }
    var stationSaving by remember(station) { mutableStateOf(false) }
    var clipboardDialogOpen by remember(instanceId, clipboardAvailable) { mutableStateOf(false) }
    var microphoneOpen by remember(instanceId, inPip, vm.status) { mutableStateOf(false) }
    var clipboardJob by remember(instanceId, clipboardAvailable) { mutableStateOf<Job?>(null) }

    LaunchedEffect(station, stationLoadRequest, clipboardDialogOpen) {
        if (clipboardDialogOpen && stationLoaded == null) stationLoaded = station.load()
    }

    fun saveStationChange(change: suspend () -> Boolean) {
        val host = activity ?: return
        if (stationLoaded != true || stationSaving) return
        stationSaving = true
        clipboardScope.launch {
            try {
                if (!change()) {
                    stationLoaded = null
                    stationLoadRequest++
                    Toast.makeText(host, "未能保存中转站更改，请重试", Toast.LENGTH_SHORT).show()
                }
            } finally {
                stationSaving = false
            }
        }
    }

    fun cancelClipboard() {
        clipboardDialogOpen = false
        clipboardJob?.cancel()
    }

    DisposableEffect(lifecycle, instanceId, clipboardAvailable) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) cancelClipboard()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            cancelClipboard()
        }
    }

    fun withClipboardAccess(operation: suspend (Activity) -> String) {
        if (!clipboardDialogOpen) return
        clipboardDialogOpen = false
        val host = activity ?: return
        if (clipboardJob != null || !clipboardAvailable ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || host.isInPictureInPictureMode
        ) return

        val job = clipboardScope.launch(start = CoroutineStart.LAZY) {
            // Android only exposes the phone clipboard after the dialog returns focus to the activity.
            val focused = withTimeoutOrNull(CLIPBOARD_FOCUS_TIMEOUT_MS) {
                while (!view.hasWindowFocus() || !host.hasWindowFocus()) delay(16)
                true
            } == true
            if (!focused) {
                Toast.makeText(host, "未能返回内嵌系统窗口，请重试", Toast.LENGTH_SHORT).show()
                return@launch
            }
            if (vm.status != VMStatus.RUNNING || host.isInPictureInPictureMode) return@launch

            val windowObserver = view.viewTreeObserver
            val focusListener = ViewTreeObserver.OnWindowFocusChangeListener { hasFocus ->
                if (!hasFocus) cancel()
            }
            windowObserver.addOnWindowFocusChangeListener(focusListener)
            try {
                val message = operation(host)
                ensureActive()
                Toast.makeText(host, message, Toast.LENGTH_SHORT).show()
            } finally {
                if (windowObserver.isAlive) windowObserver.removeOnWindowFocusChangeListener(focusListener)
            }
        }
        clipboardJob = job
        job.invokeOnCompletion { clipboardJob = null }
        job.start()
    }

    LaunchedEffect(lifecycle, instanceId, vm.status, inPip) {
        if (!inPip && vm.status == VMStatus.RUNNING) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                vm.shareLocation(instanceId)
            }
        }
    }
    var pipPrompt by remember { mutableStateOf<PipPrompt?>(null) }
    var guestBounds by remember { mutableStateOf<Rect?>(null) }
    LaunchedEffect(inPip, vm.guestWidth, vm.guestHeight, guestBounds) {
        if (inPip) pip?.updateGuestSize(vm.guestWidth, vm.guestHeight, guestBounds)
    }

    DisposableEffect(instanceId) {
        vm.attach(instanceId)
        onDispose { vm.detach() }
    }
    DisposableEffect(vm) {
        val handler = { event: KeyEvent -> vm.onHardwareKey(event) }
        GuestKeys.handler = handler
        onDispose { if (GuestKeys.handler === handler) GuestKeys.handler = null }
    }

    var controlsVisible by remember { mutableStateOf(false) }
    LaunchedEffect(inPip) {
        if (inPip) {
            controlsVisible = false
        } else if (navButtons == NavButtonsMode.ALWAYS) {
            // Back from the floating window: restore the always-on controls
            controlsVisible = true
        }
    }
    val chrome = GuestChrome.visibility(
        inPip = inPip,
        controlsRequested = controlsVisible,
        guestActive = vm.isActive,
        revealHandleWanted = navButtons == NavButtonsMode.AUTO_HIDE,
        statusOverlayWanted = !vm.hasFrame || !vm.isActive,
    )
    LaunchedEffect(navButtons) { controlsVisible = navButtons == NavButtonsMode.ALWAYS }
    LaunchedEffect(controlsVisible, navButtons) {
        if (controlsVisible && navButtons != NavButtonsMode.ALWAYS) {
            delay(CONTROLS_TIMEOUT_MS)
            controlsVisible = false
        }
    }

    // The system back gesture goes to the guest while it runs, and leaves this screen otherwise
    BackHandler(enabled = vm.isActive) { vm.pressBack() }

    val guestAspect = if (vm.guestWidth > 0 && vm.guestHeight > 0) vm.guestWidth.toFloat() / vm.guestHeight else 9f / 16f

    Box(modifier = modifier.fillMaxSize().background(Color.Black)) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(if (avoidCutout) Modifier.windowInsetsPadding(WindowInsets.displayCutout) else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            GuestSurface(
                onSurfaceReady = vm::onSurfaceReady,
                onSurfaceDestroyed = vm::onSurfaceDestroyed,
                onTouch = vm::onTouch,
                onThreeFingerTouch = { controlsVisible = true },
                touchEnabled = !inPip,
                modifier = (if (screenFit == ScreenFit.KEEP_ASPECT) Modifier.aspectRatio(guestAspect) else Modifier.fillMaxSize())
                    .onGloballyPositioned { coordinates ->
                        val b = coordinates.boundsInWindow()
                        guestBounds = Rect(b.left.roundToInt(), b.top.roundToInt(), b.right.roundToInt(), b.bottom.roundToInt())
                    },
            )
        }

        if (chrome.revealHandle) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 6.dp)
                    .clickable { controlsVisible = true }
                    .padding(horizontal = 24.dp, vertical = 8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .width(44.dp)
                        .height(5.dp)
                        .background(Color.White.copy(alpha = 0.4f), RoundedCornerShape(50)),
                )
            }
        }

        AnimatedVisibility(
            visible = chrome.controls,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter)
                .then(if (avoidCutout) Modifier.windowInsetsPadding(WindowInsets.displayCutout) else Modifier),
        ) {
            GuestControls(
                onBack = vm::pressBack,
                onHome = vm::pressHome,
                onRecents = vm::pressRecents,
                onMic = if (!inPip && vm.status == VMStatus.RUNNING) {
                    { microphoneOpen = true }
                } else null,
                onClipboard = if (clipboardAvailable) {
                    { if (clipboardJob == null) clipboardDialogOpen = true }
                } else {
                    null
                },
                onExit = {
                    cancelClipboard()
                    onBack()
                },
                onStop = {
                    cancelClipboard()
                    vm.stopInstance()
                    onBack()
                },
                onPip = if (pip == null) {
                    null
                } else {
                    {
                        // Close the three-finger controls first, then float the guest
                        cancelClipboard()
                        controlsVisible = navButtons == NavButtonsMode.ALWAYS
                        val result = pip.enter(vm.guestWidth, vm.guestHeight, guestBounds)
                        if (result != EnterResult.ENTERED) pipPrompt = PictureInPictureHelper.promptFor(result)
                    }
                },
                modifier = Modifier.padding(bottom = 24.dp),
            )
        }

        StatusOverlay(
            visible = chrome.statusOverlay,
            name = vm.instanceName,
            status = vm.status,
            error = vm.errorText,
            showHint = navButtons == NavButtonsMode.HIDDEN,
            onClose = onBack,
        )

        if (microphoneOpen) {
            GuestMicDialog(instanceId) { microphoneOpen = false }
        }
        if (clipboardAvailable && clipboardDialogOpen) {
            GuestClipboardDialog(
                items = station.items,
                loaded = stationLoaded,
                saving = stationSaving,
                onRetryLoad = {
                    stationLoaded = null
                    stationLoadRequest++
                },
                onTransfer = { push ->
                    withClipboardAccess { host -> GuestClipboard.transfer(host, instanceId, push) }
                },
                onCollect = { fromPhone ->
                    if (stationLoaded == true && !stationSaving) {
                        withClipboardAccess { host ->
                            val result = GuestClipboard.collect(host, instanceId, fromPhone)
                            currentCoroutineContext().ensureActive()
                            val message = result.fold(
                                onSuccess = { text ->
                                    if (station.add(text)) "已保存到中转站" else "未能保存到中转站，请重试"
                                },
                                onFailure = { it.message ?: "收取失败" },
                            )
                            currentCoroutineContext().ensureActive()
                            clipboardDialogOpen = true
                            message
                        }
                    }
                },
                onDeliver = { toPhone, text ->
                    withClipboardAccess { host -> GuestClipboard.deliver(host, instanceId, toPhone, text) }
                },
                onRemove = { text -> saveStationChange { station.remove(text) } },
                onClear = { saveStationChange { station.clear() } },
                onDismiss = { clipboardDialogOpen = false },
            )
        }

        pipPrompt?.let { prompt ->
            PipPromptDialog(
                prompt = prompt,
                onOpenSettings = {
                    pipPrompt = null
                    pip?.openPipSettings()
                },
                onDismiss = { pipPrompt = null },
            )
        }
    }
}

@Composable
private fun PipPromptDialog(prompt: PipPrompt, onOpenSettings: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(prompt.title) },
        text = { Text(prompt.message) },
        confirmButton = {
            if (prompt.offerSettings) {
                TextButton(onClick = onOpenSettings) { Text("去设置") }
            } else {
                TextButton(onClick = onDismiss) { Text("知道了") }
            }
        },
        dismissButton = if (prompt.offerSettings) {
            { TextButton(onClick = onDismiss) { Text("取消") } }
        } else {
            null
        },
    )
}

@Composable
private fun StatusOverlay(visible: Boolean, name: String, status: VMStatus, error: String?, showHint: Boolean, onClose: () -> Unit) {
    if (!visible) return
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.9f)),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(32.dp)) {
            val failed = status == VMStatus.ERROR
            val stopped = status == VMStatus.STOPPED
            Text(
                text = when {
                    failed -> "Could not start ${name.ifBlank { "the instance" }}"
                    stopped -> "${name.ifBlank { "The instance" }} is not running"
                    else -> "Starting ${name.ifBlank { "instance" }}…"
                },
                style = MaterialTheme.typography.titleMedium,
                color = Color.White,
                textAlign = TextAlign.Center,
            )
            if (failed && !error.isNullOrBlank()) {
                Spacer(Modifier.height(12.dp))
                Text(
                    error,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White.copy(alpha = 0.75f),
                    textAlign = TextAlign.Center
                )
            }
            if (failed || stopped) {
                Spacer(Modifier.height(20.dp))
                Button(onClick = onClose) { Text("Back to instances") }
            } else if (showHint) {
                Spacer(Modifier.height(16.dp))
                Text(
                    "Touch the screen with three fingers to show the controls.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White.copy(alpha = 0.6f),
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

// Hides the status and navigation bars, and keeps the phone upright when the guest fills the screen
@Composable
private fun ImmersiveEffect(lockPortrait: Boolean) {
    val view = LocalView.current
    DisposableEffect(lockPortrait) {
        val activity = view.context.findActivity()
        val controller = activity?.window?.let { WindowCompat.getInsetsController(it, view) }
        val previousOrientation = activity?.requestedOrientation
        controller?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller?.hide(WindowInsetsCompat.Type.systemBars())
        if (lockPortrait) activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        onDispose {
            controller?.show(WindowInsetsCompat.Type.systemBars())
            if (activity != null && previousOrientation != null) activity.requestedOrientation = previousOrientation
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
private fun GuestSurface(
    onSurfaceReady: (android.view.Surface) -> Unit,
    onSurfaceDestroyed: () -> Unit,
    onTouch: (action: Int, actionIndex: Int, points: List<TouchPoint>) -> Unit,
    onThreeFingerTouch: () -> Unit,
    modifier: Modifier = Modifier,
    touchEnabled: Boolean = true,
) {
    val currentReady by rememberUpdatedState(onSurfaceReady)
    val currentDestroyed by rememberUpdatedState(onSurfaceDestroyed)
    val currentTouch by rememberUpdatedState(onTouch)
    val currentThree by rememberUpdatedState(onThreeFingerTouch)
    val currentTouchEnabled by rememberUpdatedState(touchEnabled)

    AndroidView(
        factory = { context ->
            SurfaceView(context).apply {
                holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) = currentReady(holder.surface)

                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

                    override fun surfaceDestroyed(holder: SurfaceHolder) = currentDestroyed()
                })
                var swallowed = false
                setOnTouchListener { v, event ->
                    // In the PiP window touches belong to the system (expand / close), never to the guest
                    if (!currentTouchEnabled) return@setOnTouchListener true
                    val action = event.actionMasked
                    if (action == MotionEvent.ACTION_DOWN) swallowed = false
                    if (!swallowed && action == MotionEvent.ACTION_POINTER_DOWN && event.pointerCount >= 3) {
                        swallowed = true
                        currentTouch(GuestProtocol.ACTION_CANCEL, 0, event.toPoints(v.width, v.height))
                        currentThree()
                    } else if (!swallowed && v.width > 0 && v.height > 0) {
                        currentTouch(action, event.actionIndex, event.toPoints(v.width, v.height))
                    }
                    true
                }
            }
        },
        modifier = modifier,
    )
}

private fun MotionEvent.toPoints(width: Int, height: Int): List<TouchPoint> {
    val w = width.coerceAtLeast(1).toFloat()
    val h = height.coerceAtLeast(1).toFloat()
    return List(pointerCount) { i -> TouchPoint(getPointerId(i), getX(i) / w, getY(i) / h) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GuestControls(
    onBack: () -> Unit,
    onHome: () -> Unit,
    onRecents: () -> Unit,
    onExit: () -> Unit,
    onStop: () -> Unit,
    onMic: (() -> Unit)? = null,
    onClipboard: (() -> Unit)? = null,
    onPip: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    FlowRow(
        modifier = modifier
            .background(Color.Black.copy(alpha = 0.55f), RoundedCornerShape(24.dp))
            .padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        ControlButton(onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") }
        ControlButton(onHome) { Icon(Icons.Filled.Home, contentDescription = "Home") }
        ControlButton(onRecents) { Icon(Icons.Filled.Square, contentDescription = "Recents") }
        if (onMic != null) {
            ControlButton(onMic) { Icon(Icons.Filled.Mic, contentDescription = "麦克风与输入电平") }
        }
        if (onClipboard != null) {
            ControlButton(onClipboard) { Icon(Icons.Filled.ContentPaste, contentDescription = "剪贴板中转站") }
        }
        if (onPip != null) {
            ControlButton(onPip) { Icon(Icons.Filled.PictureInPictureAlt, contentDescription = "悬浮小窗 / 画中画") }
        }
        ControlButton(onExit) { Icon(Icons.Filled.Close, contentDescription = "Leave, keep running") }
        ControlButton(onStop) { Icon(Icons.Filled.PowerSettingsNew, contentDescription = "Stop instance") }
    }
}

@Composable
private fun ControlButton(onClick: () -> Unit, content: @Composable () -> Unit) {
    FloatingActionButton(
        onClick = onClick,
        modifier = Modifier.size(44.dp),
        containerColor = Color.White.copy(alpha = 0.15f),
        contentColor = Color.White,
        content = content,
    )
}
