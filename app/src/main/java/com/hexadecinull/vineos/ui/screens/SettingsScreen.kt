package com.hexadecinull.vineos.ui.screens

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.hexadecinull.vineos.BuildConfig
import com.hexadecinull.vineos.data.models.ConversationMode
import com.hexadecinull.vineos.data.models.GuestResolution
import com.hexadecinull.vineos.data.models.NavButtonsMode
import com.hexadecinull.vineos.data.models.ScreenFit
import com.hexadecinull.vineos.data.models.SpeechBroadcastMode
import com.hexadecinull.vineos.shizuku.ShizukuStatus
import com.hexadecinull.vineos.ui.components.AppUpdateSection
import com.hexadecinull.vineos.ui.components.StorageSizePicker
import com.hexadecinull.vineos.update.AppUpdateUiState
import com.hexadecinull.vineos.update.ReleaseCandidate
import com.hexadecinull.vineos.ui.components.rememberMaxStorageMb
import com.hexadecinull.vineos.ui.viewmodel.ProbeState

data class AppSettings(
    val dynamicColor: Boolean = true,
    val keepScreenOn: Boolean = true,
    val defaultRamMb: Int = 1024,
    val defaultStorageMb: Int = 4096,
    val defaultCpuCores: Int = 0,
    val showTechnicalInfo: Boolean = false,
    val allowRootInstances: Boolean = false,
    val navButtons: NavButtonsMode = NavButtonsMode.HIDDEN,
    val screenFit: ScreenFit = ScreenFit.FILL,
    val guestResolution: GuestResolution = GuestResolution.BALANCED,
    val avoidCutout: Boolean = false,
    val guestNetwork: Boolean = true,
    val gpuAcceleration: Boolean = false,
    val defaultConversationMode: ConversationMode = ConversationMode.FREE_TALK,
    val cloudRealtimeVoice: Boolean = false,
    val speechBroadcastMode: SpeechBroadcastMode = SpeechBroadcastMode.OFF,
    val agentOsEnglishUi: Boolean = false,
    val dualVolumeVoiceShortcut: Boolean = true,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    settings: AppSettings,
    onSettingsChange: (AppSettings) -> Unit,
    onAboutClick: () -> Unit,
    onOpenShortcuts: () -> Unit,
    shizukuStatus: ShizukuStatus,
    onRequestShizukuPermission: () -> Unit,
    probeState: ProbeState,
    onRunProbe: () -> Unit,
    updateUiState: AppUpdateUiState,
    onCheckUpdate: () -> Unit,
    onDownloadHostUpdate: (ReleaseCandidate) -> Unit,
    onCancelHostDownload: () -> Unit,
    onInstallOrRequestPermission: () -> Unit,
    onSyncGuestAgentOs: (ReleaseCandidate, Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val maxStorageMb = rememberMaxStorageMb()
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                )
            )
        },
        modifier = modifier
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(bottom = 24.dp)
        ) {
            SettingsSection(title = "语音与对话配置") {
                ChoiceSettingsItem(
                    icon = Icons.Outlined.RecordVoiceOver,
                    title = "默认对话模式",
                    options = ConversationMode.entries,
                    selected = settings.defaultConversationMode,
                    label = { it.label },
                    description = { it.description },
                    onSelect = { onSettingsChange(settings.copy(defaultConversationMode = it)) },
                )
                Text(
                    "长按悬浮球始终直接进入「按住说话」对话模式（默认静音，按住悬浮球开麦，松开静音），不会修改此默认项。修改后自动同步至容器内 AgentOS 实时生效。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
                SwitchSettingsItem(
                    icon = Icons.Outlined.CloudQueue,
                    title = "ChatGPT 云端实时语音",
                    subtitle = "开启后语音会话使用 ChatGPT 云端实时双向语音（同步至 AgentOS）",
                    checked = settings.cloudRealtimeVoice,
                    onCheckedChange = { onSettingsChange(settings.copy(cloudRealtimeVoice = it)) },
                )
                ChoiceSettingsItem(
                    icon = Icons.Outlined.VolumeUp,
                    title = "语音播报模式",
                    options = SpeechBroadcastMode.entries,
                    selected = settings.speechBroadcastMode,
                    label = { it.label },
                    description = { it.description },
                    onSelect = { onSettingsChange(settings.copy(speechBroadcastMode = it)) },
                )
                SwitchSettingsItem(
                    icon = Icons.Outlined.Translate,
                    title = "AgentOS 英文界面",
                    subtitle = "切换容器内 AgentOS 悬浮球、语音胶囊与控制台语言",
                    checked = settings.agentOsEnglishUi,
                    onCheckedChange = { onSettingsChange(settings.copy(agentOsEnglishUi = it)) },
                )
                MicrophonePermissionSettings()
            }

            SettingsSection(title = "快捷操作") {
                SwitchSettingsItem(
                    icon = Icons.Outlined.Keyboard,
                    title = "双音量键切换语音模式",
                    subtitle = "同时按下音量+与音量-快速启动或退出语音模式（按默认对话模式启动）",
                    checked = settings.dualVolumeVoiceShortcut,
                    onCheckedChange = { onSettingsChange(settings.copy(dualVolumeVoiceShortcut = it)) },
                )
                NavigateSettingsItem(
                    icon = Icons.Outlined.AddToHomeScreen,
                    title = "App Shortcuts",
                    subtitle = "Put an app from an instance on your home screen",
                    onClick = onOpenShortcuts,
                )
            }

            SettingsSection(title = "应用更新") {
                AppUpdateSection(
                    state = updateUiState,
                    onCheckUpdate = onCheckUpdate,
                    onDownloadHost = onDownloadHostUpdate,
                    onCancelDownload = onCancelHostDownload,
                    onInstallOrRequestPermission = onInstallOrRequestPermission,
                    onSyncGuestAgentOs = onSyncGuestAgentOs,
                )
            }

            SettingsSection(title = "Appearance") {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    SwitchSettingsItem(
                        icon = Icons.Outlined.Palette,
                        title = "Material You",
                        subtitle = "Use wallpaper-based dynamic colors",
                        checked = settings.dynamicColor,
                        onCheckedChange = { onSettingsChange(settings.copy(dynamicColor = it)) }
                    )
                }
            }

            SettingsSection(title = "VM Defaults") {
                SliderSettingsItem(
                    icon = Icons.Outlined.Memory,
                    title = "Default RAM",
                    subtitle = "${settings.defaultRamMb} MB",
                    value = settings.defaultRamMb.toFloat(),
                    valueRange = 512f..4096f,
                    steps = 6,  // 512, 768, 1024, 1536, 2048, 3072, 4096
                    onValueChange = { onSettingsChange(settings.copy(defaultRamMb = it.toInt())) }
                )
                StorageSettingsItem(
                    icon = Icons.Outlined.Storage,
                    title = "Default Storage",
                    valueMb = settings.defaultStorageMb,
                    maxMb = maxStorageMb,
                    onValueChange = { onSettingsChange(settings.copy(defaultStorageMb = it)) }
                )
                SliderSettingsItem(
                    icon = Icons.Outlined.DeveloperBoard,
                    title = "Default CPU Cores",
                    subtitle = if (settings.defaultCpuCores == 0) "Unlimited" else "${settings.defaultCpuCores} cores",
                    value = settings.defaultCpuCores.toFloat(),
                    valueRange = 0f..8f,
                    steps = 7,
                    onValueChange = { onSettingsChange(settings.copy(defaultCpuCores = it.toInt())) }
                )
                SwitchSettingsItem(
                    icon = Icons.Outlined.BrightnessHigh,
                    title = "Keep Screen On",
                    subtitle = "Prevent screen from sleeping while a VM is running",
                    checked = settings.keepScreenOn,
                    onCheckedChange = { onSettingsChange(settings.copy(keepScreenOn = it)) }
                )
            }

            SettingsSection(title = "Display") {
                ChoiceSettingsItem(
                    icon = Icons.Outlined.TouchApp,
                    title = "On-screen buttons",
                    options = NavButtonsMode.entries,
                    selected = settings.navButtons,
                    label = { it.label },
                    description = { it.description },
                    onSelect = { onSettingsChange(settings.copy(navButtons = it)) },
                )
                ChoiceSettingsItem(
                    icon = Icons.Outlined.Fullscreen,
                    title = "Screen fit",
                    options = ScreenFit.entries,
                    selected = settings.screenFit,
                    label = { it.label },
                    description = { it.description },
                    onSelect = { onSettingsChange(settings.copy(screenFit = it)) },
                )
                ChoiceSettingsItem(
                    icon = Icons.Outlined.HighQuality,
                    title = "Guest resolution",
                    options = GuestResolution.entries,
                    selected = settings.guestResolution,
                    label = { it.label },
                    description = { it.description },
                    onSelect = { onSettingsChange(settings.copy(guestResolution = it)) },
                )
                SwitchSettingsItem(
                    icon = Icons.Outlined.PhoneAndroid,
                    title = "Avoid camera cutout",
                    subtitle = "Keep the guest screen below the notch or camera hole",
                    checked = settings.avoidCutout,
                    onCheckedChange = { onSettingsChange(settings.copy(avoidCutout = it)) }
                )
                Text(
                    "Screen fit and resolution apply the next time an instance starts.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                )
            }

            SettingsSection(title = "Advanced") {
                SwitchSettingsItem(
                    icon = Icons.Outlined.Wifi,
                    title = "Guest internet access",
                    subtitle = "Give instances a private network behind your phone's connection",
                    checked = settings.guestNetwork,
                    onCheckedChange = { onSettingsChange(settings.copy(guestNetwork = it)) }
                )
                SwitchSettingsItem(
                    icon = Icons.Outlined.Memory,
                    title = "GPU acceleration (experimental)",
                    subtitle = "Render rootless instances on your phone's GPU through gfxstream. Takes effect on the next start",
                    checked = settings.gpuAcceleration,
                    onCheckedChange = { onSettingsChange(settings.copy(gpuAcceleration = it)) }
                )
                SwitchSettingsItem(
                    icon = Icons.Outlined.Code,
                    title = "Show Technical Info",
                    subtitle = "Display kernel version, ABI, namespace info on instance cards",
                    checked = settings.showTechnicalInfo,
                    onCheckedChange = { onSettingsChange(settings.copy(showTechnicalInfo = it)) }
                )
                SwitchSettingsItem(
                    icon = Icons.Outlined.AdminPanelSettings,
                    title = "Allow Rooted Instances",
                    subtitle = "Enable Magisk / root in VM instances (requires host root)",
                    checked = settings.allowRootInstances,
                    onCheckedChange = { onSettingsChange(settings.copy(allowRootInstances = it)) }
                )
            }

            SettingsSection(title = "Shizuku") {
                ShizukuSettingsContent(
                    status = shizukuStatus,
                    onRequestPermission = onRequestShizukuPermission,
                    probeState = probeState,
                    onRunProbe = onRunProbe,
                )
            }

            SettingsSection(title = "About") {
                NavigateSettingsItem(
                    icon = Icons.Outlined.Info,
                    title = "About Wayondroid",
                    subtitle = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                    onClick = onAboutClick,
                )
            }
        }
    }
}

@Composable
fun SettingsSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column {
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
        )
        content()
        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
    }
}

@Composable
fun SwitchSettingsItem(icon: ImageVector, title: String, subtitle: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = {
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        },
        leadingContent = {
            Icon(
                icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        },
        trailingContent = {
            Switch(checked = checked, onCheckedChange = onCheckedChange)
        },
    )
}

@Composable
fun SliderSettingsItem(
    icon: ImageVector,
    title: String,
    subtitle: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    steps: Int,
    onValueChange: (Float) -> Unit,
) {
    Column(
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange,
            steps = steps,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
fun StorageSettingsItem(icon: ImageVector, title: String, valueMb: Int, maxMb: Int, onValueChange: (Int) -> Unit) {
    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                Text(
                    com.hexadecinull.vineos.domain.StorageSizing.format(valueMb),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        StorageSizePicker(valueMb = valueMb, maxMb = maxMb, onValueChange = onValueChange)
    }
}

@Composable
fun <T> ChoiceSettingsItem(
    icon: ImageVector,
    title: String,
    options: List<T>,
    selected: T,
    label: (T) -> String,
    description: (T) -> String,
    onSelect: (T) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = {
            Text(
                label(selected),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        leadingContent = { Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant) },
        modifier = Modifier.clickable { open = true },
    )
    if (open) {
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text(title) },
            text = {
                Column {
                    options.forEach { option ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    onSelect(option)
                                    open = false
                                }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = option == selected, onClick = null)
                            Spacer(Modifier.width(12.dp))
                            Column {
                                Text(label(option), style = MaterialTheme.typography.bodyLarge)
                                Text(
                                    description(option),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { open = false }) { Text("Close") } },
        )
    }
}

@Composable
fun InfoSettingsItem(icon: ImageVector, title: String, subtitle: String) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = {
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        leadingContent = {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        },
    )
}

@Composable
fun NavigateSettingsItem(icon: ImageVector, title: String, subtitle: String, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = {
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        leadingContent = {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        },
        trailingContent = {
            Icon(
                Icons.Outlined.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        },
        modifier = Modifier.clickable(onClick = onClick),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MicrophonePermissionSettings() {
    val context = LocalContext.current
    val permission = Manifest.permission.RECORD_AUDIO
    var granted by remember(context) {
        mutableStateOf(context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED)
    }
    val requestPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = it
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        granted = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }

    InfoSettingsItem(
        icon = Icons.Outlined.Mic,
        title = "Guest microphone",
        subtitle = (if (granted) "Permission allowed. " else "Permission not granted. ") +
            "Lets apps in rootless guests use your phone’s microphone while Wayondroid is visible. " +
            "Guest Android still controls which apps can record.",
    )
    FlowRow(
        modifier = Modifier.padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (!granted) {
            FilledTonalButton(onClick = { requestPermission.launch(permission) }) {
                Text("Allow microphone")
            }
        }
        TextButton(onClick = {
            val appDetails = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", context.packageName, null),
            )
            try {
                context.startActivity(appDetails)
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(context, "Open Android Settings, then Apps → Wayondroid → Permissions.", Toast.LENGTH_LONG).show()
            }
        }) {
            Text("Manage permissions")
        }
    }
}

@Composable
private fun ShizukuSettingsContent(status: ShizukuStatus, onRequestPermission: () -> Unit, probeState: ProbeState, onRunProbe: () -> Unit) {
    val (statusText, statusColor) = when {
        !status.isInstalled -> "Not installed" to MaterialTheme.colorScheme.onSurfaceVariant
        !status.isRunning -> "Installed, not running" to MaterialTheme.colorScheme.onSurfaceVariant
        !status.isGranted -> "Running, permission not granted" to MaterialTheme.colorScheme.error
        else -> "Connected (uid ${status.serverUid})" to MaterialTheme.colorScheme.primary
    }

    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Icon(Icons.Outlined.Bolt, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Column(modifier = Modifier.weight(1f)) {
                Text("Shizuku", style = MaterialTheme.typography.bodyLarge)
                Text(statusText, style = MaterialTheme.typography.bodySmall, color = statusColor)
            }
        }

        Spacer(Modifier.height(8.dp))

        when {
            !status.isInstalled -> Text(
                "Install Shizuku from shizuku.rikka.app, then enable it via Wireless debugging or root",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            !status.isRunning -> Text(
                "Start Shizuku from its own app (Developer options → Wireless debugging, or a root shell)",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            !status.isGranted -> FilledTonalButton(onClick = onRequestPermission) { Text("Grant permission") }
            else -> {
                FilledTonalButton(onClick = onRunProbe, enabled = probeState !is ProbeState.Running) {
                    Text(if (probeState is ProbeState.Running) "Testing…" else "Test namespace access")
                }
                when (probeState) {
                    is ProbeState.Done -> {
                        val r = probeState.result
                        val summary = if (r.unshareOk && r.mountOk) {
                            "This privilege level can set up VM containers without root"
                        } else {
                            "Blocked: unshare ${if (r.unshareOk) "ok" else "errno ${r.unshareErrno}"}, " +
                                "mount ${if (r.mountOk) "ok" else "errno ${r.mountErrno}"}"
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            summary,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (r.unshareOk && r.mountOk) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        )
                    }
                    is ProbeState.Failed -> {
                        Spacer(Modifier.height(6.dp))
                        Text(probeState.message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                    else -> {}
                }
            }
        }
    }
}
