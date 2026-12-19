package com.hexadecinull.vineos.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.Android
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hexadecinull.vineos.data.models.VMInstance
import com.hexadecinull.vineos.data.models.VMStatus
import com.hexadecinull.vineos.domain.apk.InstanceApkQueueSummary
import com.hexadecinull.vineos.ui.theme.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InstanceCard(
    instance: VMInstance,
    onLaunchClick: (VMInstance) -> Unit,
    onPauseClick: (VMInstance) -> Unit = {},
    onResumeClick: (VMInstance) -> Unit = onLaunchClick,
    onStopClick: (VMInstance) -> Unit,
    onCardClick: (VMInstance) -> Unit,
    onDetailsClick: (VMInstance) -> Unit,
    onDeleteClick: (VMInstance) -> Unit,
    apkQueueSummary: InstanceApkQueueSummary = InstanceApkQueueSummary(),
    onInstallApkClick: (VMInstance) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var showMenu by remember { mutableStateOf(false) }

    val statusColor by animateColorAsState(
        targetValue = instance.status.toColor(),
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "statusColor",
    )

    ElevatedCard(
        onClick = { onCardClick(instance) },
        modifier = modifier.fillMaxWidth(),
        elevation = CardDefaults.elevatedCardElevation(defaultElevation = 2.dp),
        shape = RoundedCornerShape(16.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(contentAlignment = Alignment.BottomEnd) {
                    Box(
                        modifier = Modifier
                            .size(52.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(MaterialTheme.colorScheme.secondaryContainer),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(text = instance.iconEmoji, fontSize = 26.sp)
                    }
                    Box(
                        modifier = Modifier
                            .size(14.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.surface)
                            .padding(2.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .clip(CircleShape)
                                .background(statusColor),
                        )
                    }
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Text(
                        text = instance.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                    )
                    Text(
                        text = instance.androidVersionDisplay,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        StatusChip(status = instance.status, color = statusColor)
                        if (instance.isRooted) SuChip()
                        if (apkQueueSummary.hasVisibleBadge) {
                            PendingApkBadgeChip(
                                summary = apkQueueSummary,
                                onClick = { onInstallApkClick(instance) },
                            )
                        }
                    }
                }

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    when (instance.status) {
                        VMStatus.STOPPED, VMStatus.ERROR -> {
                            FilledIconButton(
                                onClick = { onLaunchClick(instance) },
                                modifier = Modifier.size(40.dp),
                                colors = IconButtonDefaults.filledIconButtonColors(
                                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                                ),
                            ) {
                                Icon(
                                    Icons.Filled.PlayArrow,
                                    contentDescription = "Start ${instance.name}",
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }
                        VMStatus.RUNNING, VMStatus.BOOTING, VMStatus.PAUSED -> {
                            Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                if (instance.status == VMStatus.RUNNING) {
                                    IconButton(
                                        onClick = { onPauseClick(instance) },
                                        modifier = Modifier.size(36.dp),
                                    ) {
                                        Icon(
                                            Icons.Filled.Pause,
                                            contentDescription = "Sleep ${instance.name}",
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(20.dp),
                                        )
                                    }
                                } else if (instance.status == VMStatus.PAUSED) {
                                    FilledIconButton(
                                        onClick = { onResumeClick(instance) },
                                        modifier = Modifier.size(36.dp),
                                        colors = IconButtonDefaults.filledIconButtonColors(
                                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                                        ),
                                    ) {
                                        Icon(
                                            Icons.Filled.PlayArrow,
                                            contentDescription = "Resume ${instance.name}",
                                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                            modifier = Modifier.size(20.dp),
                                        )
                                    }
                                }
                                FilledIconButton(
                                    onClick = { onStopClick(instance) },
                                    modifier = Modifier.size(36.dp),
                                    colors = IconButtonDefaults.filledIconButtonColors(
                                        containerColor = MaterialTheme.colorScheme.errorContainer,
                                    ),
                                ) {
                                    Icon(
                                        Icons.Filled.Stop,
                                        contentDescription = "Stop ${instance.name}",
                                        tint = MaterialTheme.colorScheme.onErrorContainer,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                        }
                        else -> Spacer(Modifier.size(40.dp))
                    }

                    Box {
                        IconButton(
                            onClick = { showMenu = true },
                            modifier = Modifier.size(40.dp),
                        ) {
                            Icon(
                                Icons.Filled.MoreVert,
                                contentDescription = "More options",
                                modifier = Modifier.size(20.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                            DropdownMenuItem(
                                text = { Text("安装 APK") },
                                onClick = {
                                    showMenu = false
                                    onInstallApkClick(instance)
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("View Details") },
                                onClick = {
                                    showMenu = false
                                    onDetailsClick(instance)
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Delete", color = MaterialTheme.colorScheme.error) },
                                onClick = {
                                    showMenu = false
                                    onDeleteClick(instance)
                                },
                                enabled = instance.status == VMStatus.STOPPED,
                            )
                        }
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val hint = when {
                    apkQueueSummary.installingCount > 0 -> "正在后台静默安装 APK..."
                    apkQueueSummary.pendingCount > 0 -> "待装 ${apkQueueSummary.pendingCount} 个 APK（下次启动自动安装）"
                    apkQueueSummary.failedCount > 0 -> "${apkQueueSummary.failedCount} 个 APK 安装失败，点击查看"
                    instance.status == VMStatus.RUNNING -> "运行中 · 支持直接安装 APK"
                    else -> "免启动 · 支持离线写入 APK"
                }
                Text(
                    text = hint,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (apkQueueSummary.failedCount > 0) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.weight(1f),
                )
                FilledTonalButton(
                    onClick = { onInstallApkClick(instance) },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.height(34.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Android,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = if (apkQueueSummary.activePendingCount > 0) {
                            "安装 APK (${apkQueueSummary.activePendingCount})"
                        } else {
                            "安装 APK"
                        },
                        style = MaterialTheme.typography.labelMedium,
                    )
                }
            }
        }
    }
}

@Composable
private fun PendingApkBadgeChip(
    summary: InstanceApkQueueSummary,
    onClick: () -> Unit,
) {
    val isError = summary.activePendingCount == 0 && summary.failedCount > 0
    val container = if (isError) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.primaryContainer
    }
    val content = if (isError) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onPrimaryContainer
    }
    val label = when {
        summary.installingCount > 0 -> "安装中 ${summary.installingCount}"
        summary.pendingCount > 0 -> "待装 ${summary.pendingCount} 个 APK"
        else -> "${summary.failedCount} 个失败"
    }
    Surface(
        onClick = onClick,
        color = container,
        shape = RoundedCornerShape(6.dp),
    ) {
        Text(
            text = label,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelSmall,
            color = content,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun StatusChip(status: VMStatus, color: Color) {
    Surface(color = color.copy(alpha = 0.15f), shape = RoundedCornerShape(6.dp)) {
        Text(
            text = status.displayName(),
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelSmall,
            color = color,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
private fun SuChip() {
    Surface(color = MaterialTheme.colorScheme.tertiaryContainer, shape = RoundedCornerShape(6.dp)) {
        Text(
            text = "SU",
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onTertiaryContainer,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
        )
    }
}

fun VMStatus.toColor(): Color = when (this) {
    VMStatus.RUNNING -> VineStatusRunning
    VMStatus.STOPPED -> VineStatusStopped
    VMStatus.BOOTING -> VineStatusBooting
    VMStatus.ERROR -> VineStatusError
    VMStatus.PAUSED -> VineStatusPaused
}

fun VMStatus.displayName(): String = when (this) {
    VMStatus.RUNNING -> "Running"
    VMStatus.STOPPED -> "Stopped"
    VMStatus.BOOTING -> "Booting…"
    VMStatus.ERROR -> "Error"
    VMStatus.PAUSED -> "Paused"
}
