package com.hexadecinull.vineos.ui.components

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Android
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.FileOpen
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hexadecinull.vineos.data.models.VMInstance
import com.hexadecinull.vineos.data.models.VMStatus
import com.hexadecinull.vineos.domain.apk.InstanceApkQueueSummary
import com.hexadecinull.vineos.domain.apk.ParsedApkMetadata
import com.hexadecinull.vineos.domain.apk.PendingApkEntry
import com.hexadecinull.vineos.domain.apk.PendingApkStatus
import com.hexadecinull.vineos.ui.viewmodel.ApkInstallDialogState
import java.util.Locale

@Composable
fun InstanceApkInstallDialog(
    instance: VMInstance,
    queueSummary: InstanceApkQueueSummary,
    dialogState: ApkInstallDialogState,
    onDismiss: () -> Unit,
    onPickApks: (List<Uri>) -> Unit,
    onRemoveSelectedApk: (ParsedApkMetadata) -> Unit,
    onConfirmInstallOrEnqueue: () -> Unit,
    onRemoveQueuedEntry: (String) -> Unit,
    onRetryFailedEntry: (String) -> Unit,
    onClearFinishedQueue: () -> Unit,
) {
    val isRunning = instance.status == VMStatus.RUNNING
    val apkPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isNotEmpty()) {
            onPickApks(uris)
        }
    }

    AlertDialog(
        onDismissRequest = {
            if (!dialogState.isExecuting) onDismiss()
        },
        icon = {
            Icon(
                imageVector = Icons.Outlined.Android,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
        },
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "安装 APK · ${instance.name}",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Surface(
                    color = if (isRunning) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.secondaryContainer
                    },
                    shape = RoundedCornerShape(8.dp),
                ) {
                    Text(
                        text = if (isRunning) {
                            "实例运行中 · 将立即直接安装"
                        } else {
                            "实例未启动 · 将写入离线待装队列，下次启动自动静默安装"
                        },
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isRunning) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        },
                    )
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 440.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(
                    onClick = {
                        apkPicker.launch(
                            arrayOf(
                                "application/vnd.android.package-archive",
                                "application/octet-stream",
                                "*/*",
                            ),
                        )
                    },
                    enabled = !dialogState.isExecuting && !dialogState.isParsingSelection,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.FileOpen,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(if (dialogState.selectedApks.isEmpty()) "选择本地 APK 文件（可多选）" else "继续添加更多 APK")
                }

                if (dialogState.isParsingSelection) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Text("正在解析 APK 信息...", style = MaterialTheme.typography.bodySmall)
                    }
                }

                if (dialogState.parseErrors.isNotEmpty()) {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            dialogState.parseErrors.forEach { err ->
                                Text(
                                    text = err,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                )
                            }
                        }
                    }
                }

                if (dialogState.selectedApks.isNotEmpty()) {
                    Text(
                        text = "已选待操作 APK（${dialogState.selectedApks.size}）",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    dialogState.selectedApks.forEach { apk ->
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerHighest,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = apk.appName,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = apk.packageName,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = "v${apk.versionName} (${apk.versionCode}) · ${formatApkSize(apk.sizeBytes)}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                IconButton(
                                    onClick = { onRemoveSelectedApk(apk) },
                                    enabled = !dialogState.isExecuting,
                                    modifier = Modifier.size(32.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.Close,
                                        contentDescription = "移除",
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }

                    Button(
                        onClick = onConfirmInstallOrEnqueue,
                        enabled = !dialogState.isExecuting && !dialogState.isParsingSelection,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (dialogState.isExecuting) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(if (isRunning) "正在安装..." else "正在写入队列...")
                        } else {
                            Text(
                                if (isRunning) {
                                    "立即安装到「${instance.name}」（${dialogState.selectedApks.size}）"
                                } else {
                                    "写入待装队列（${dialogState.selectedApks.size}）"
                                },
                            )
                        }
                    }
                }

                if (dialogState.executionResults.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        dialogState.executionResults.forEach { res ->
                            Surface(
                                color = if (res.success) {
                                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
                                } else {
                                    MaterialTheme.colorScheme.errorContainer
                                },
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(8.dp),
                                    verticalAlignment = Alignment.Top,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Icon(
                                        imageVector = if (res.success) Icons.Outlined.CheckCircle else Icons.Outlined.ErrorOutline,
                                        contentDescription = null,
                                        tint = if (res.success) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.error
                                        },
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = res.appName,
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        Text(
                                            text = res.message,
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (queueSummary.entries.isNotEmpty()) {
                    HorizontalDivider()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "离线安装队列（待装 ${queueSummary.pendingCount}）",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        if (queueSummary.installedCount > 0 || queueSummary.failedCount > 0) {
                            TextButton(
                                onClick = onClearFinishedQueue,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            ) {
                                Text("清理已结束", style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                    queueSummary.entries.forEach { entry ->
                        QueuedApkRow(
                            entry = entry,
                            isRetrying = dialogState.retryingEntryId == entry.id,
                            onRemove = { onRemoveQueuedEntry(entry.id) },
                            onRetry = { onRetryFailedEntry(entry.id) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !dialogState.isExecuting,
            ) {
                Text("关闭")
            }
        },
    )
}

@Composable
private fun QueuedApkRow(
    entry: PendingApkEntry,
    isRetrying: Boolean,
    onRemove: () -> Unit,
    onRetry: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when (entry.status) {
                    PendingApkStatus.PENDING -> Icon(
                        Icons.Outlined.Schedule,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                    PendingApkStatus.INSTALLING -> CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                    )
                    PendingApkStatus.INSTALLED -> Icon(
                        Icons.Outlined.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp),
                    )
                    PendingApkStatus.FAILED -> Icon(
                        Icons.Outlined.ErrorOutline,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(18.dp),
                    )
                }

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = entry.appName,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${entry.packageName} · v${entry.versionName} · ${formatApkSize(entry.sizeBytes)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                if (entry.status == PendingApkStatus.FAILED) {
                    IconButton(
                        onClick = onRetry,
                        enabled = !isRetrying,
                        modifier = Modifier.size(30.dp),
                    ) {
                        if (isRetrying) {
                            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(
                                Icons.Outlined.Refresh,
                                contentDescription = "重试",
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
                if (entry.status != PendingApkStatus.INSTALLING) {
                    IconButton(
                        onClick = onRemove,
                        modifier = Modifier.size(30.dp),
                    ) {
                        Icon(
                            Icons.Outlined.DeleteOutline,
                            contentDescription = "移除",
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }

            val statusLine = when (entry.status) {
                PendingApkStatus.PENDING -> "待装 · 下次启动该实例时将自动静默安装"
                PendingApkStatus.INSTALLING -> "正在静默安装到容器..."
                PendingApkStatus.INSTALLED -> "已自动安装完成"
                PendingApkStatus.FAILED -> entry.errorMessage ?: "安装失败"
            }
            Text(
                text = statusLine,
                style = MaterialTheme.typography.labelSmall,
                color = if (entry.status == PendingApkStatus.FAILED) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
    }
}

private fun formatApkSize(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.0f KB", kb)
    val mb = kb / 1024.0
    return String.format(Locale.US, "%.1f MB", mb)
}
