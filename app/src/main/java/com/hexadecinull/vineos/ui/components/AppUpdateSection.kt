package com.hexadecinull.vineos.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.hexadecinull.vineos.update.AppUpdateUiState
import com.hexadecinull.vineos.update.GuestAgentOsSyncStatus
import com.hexadecinull.vineos.update.HostUpdateStatus
import com.hexadecinull.vineos.update.ReleaseCandidate
import com.hexadecinull.vineos.update.ReleaseParser

@Composable
fun AppUpdateSection(
    state: AppUpdateUiState,
    onCheckUpdate: () -> Unit,
    onDownloadHost: (ReleaseCandidate) -> Unit,
    onCancelDownload: () -> Unit,
    onInstallOrRequestPermission: () -> Unit,
    onSyncGuestAgentOs: (ReleaseCandidate, Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    Card(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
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
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.SystemUpdate,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Column {
                        Text(
                            text = "当前版本 ${state.currentVersionName}",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "versionCode ${state.currentVersionCode} · ${state.currentCommitSha.take(12)} · 签名 ${state.installedCertShortFingerprint}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                val isBusy = state.hostStatus is HostUpdateStatus.Checking ||
                    state.hostStatus is HostUpdateStatus.Downloading ||
                    state.hostStatus is HostUpdateStatus.Verifying
                OutlinedButton(
                    onClick = onCheckUpdate,
                    enabled = !isBusy,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text("检查更新")
                }
            }

            when (val host = state.hostStatus) {
                HostUpdateStatus.Idle -> {
                    Text(
                        text = "点击「检查更新」拉取 KarlToon-FFAC/wayondroid-ai 最新 P0 预发行版本。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                HostUpdateStatus.Checking -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text("正在检查 GitHub Releases...", style = MaterialTheme.typography.bodyMedium)
                    }
                }

                is HostUpdateStatus.UpToDate -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.CheckCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = "已是最新版本（${host.latest.versionName ?: host.latest.tagName}）",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    GuestSyncBlock(
                        candidate = host.latest,
                        hasRunningInstance = state.hasRunningInstance,
                        hasStoppedRootlessInstance = state.hasStoppedRootlessInstance,
                        syncStatus = state.guestSyncStatus,
                        onSync = onSyncGuestAgentOs,
                    )
                }

                is HostUpdateStatus.Available -> {
                    ReleaseSummaryBlock(candidate = host.latest)
                    Button(
                        onClick = { onDownloadHost(host.latest) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Download,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("下载并安装（${formatBytes(host.latest.hostApkSize)}）")
                    }
                    GuestSyncBlock(
                        candidate = host.latest,
                        hasRunningInstance = state.hasRunningInstance,
                        hasStoppedRootlessInstance = state.hasStoppedRootlessInstance,
                        syncStatus = state.guestSyncStatus,
                        onSync = onSyncGuestAgentOs,
                    )
                }

                is HostUpdateStatus.Downloading -> {
                    ReleaseSummaryBlock(candidate = host.latest)
                    val progress = if (host.totalBytes > 0L) {
                        (host.downloadedBytes.toFloat() / host.totalBytes.toFloat()).coerceIn(0f, 1f)
                    } else {
                        null
                    }
                    if (progress != null) {
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val pctText = progress?.let { "${(it * 100).toInt()}%" } ?: "下载中"
                        Text(
                            text = "$pctText · ${formatBytes(host.downloadedBytes)} / ${formatBytes(host.totalBytes)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        TextButton(onClick = onCancelDownload) {
                            Text("取消")
                        }
                    }
                }

                is HostUpdateStatus.Verifying -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text("正在校验 SHA-256 与签名一致性...", style = MaterialTheme.typography.bodyMedium)
                    }
                }

                is HostUpdateStatus.ReadyToInstall -> {
                    ReleaseSummaryBlock(candidate = host.latest)
                    if (host.needsInstallPermission) {
                        Text(
                            text = "安装包已通过 SHA-256 与签名校验。系统需要先授予「安装未知应用」权限才能拉起覆盖安装。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.tertiary,
                        )
                    } else {
                        Text(
                            text = "安装包已通过 SHA-256 与签名校验，可直接原地覆盖升级。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    Button(
                        onClick = onInstallOrRequestPermission,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(if (host.needsInstallPermission) "前往授权安装未知应用" else "立即覆盖安装")
                    }
                }

                is HostUpdateStatus.SignatureConflict -> {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Security,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onErrorContainer,
                                )
                                Text(
                                    text = "签名不一致，无法直接覆盖安装",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                )
                            }
                            Text(
                                text = "当前手机已安装版本使用旧的随机调试签名（指纹 ${ReleaseParser.shortFingerprint(host.installedCertSha256)}），" +
                                    "而目标 Release 使用固定测试签名（指纹 ${ReleaseParser.shortFingerprint(host.apkCertSha256)}）。" +
                                    "请先备份容器数据并卸载旧版，再安装本次固定签名版；此后所有新版本均可应用内一键覆盖升级。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                        }
                    }
                }

                is HostUpdateStatus.Error -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.WarningAmber,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = host.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ReleaseSummaryBlock(candidate: ReleaseCandidate) {
    var expanded by remember(candidate.tagName) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val versionLabel = buildString {
            append(candidate.versionName ?: candidate.title)
            if (candidate.versionCode != null) {
                append(" (versionCode ${candidate.versionCode})")
            }
        }
        Text(
            text = "发现新版本：$versionLabel",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.primary,
        )
        if (candidate.publishedAt.isNotBlank()) {
            Text(
                text = "Tag: ${candidate.tagName} · 发布于 ${candidate.publishedAt}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (candidate.notes.isNotBlank()) {
            val preview = if (expanded || candidate.notes.length <= 160) {
                candidate.notes.trim()
            } else {
                candidate.notes.trim().take(160) + "..."
            }
            Text(
                text = preview,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (candidate.notes.length > 160) {
                TextButton(
                    onClick = { expanded = !expanded },
                    modifier = Modifier.padding(0.dp),
                ) {
                    Text(if (expanded) "收起更新说明" else "展开更新说明")
                }
            }
        }
    }
}

@Composable
private fun GuestSyncBlock(
    candidate: ReleaseCandidate,
    hasRunningInstance: Boolean,
    hasStoppedRootlessInstance: Boolean,
    syncStatus: GuestAgentOsSyncStatus,
    onSync: (ReleaseCandidate, Boolean) -> Unit,
) {
    if (candidate.agentOsApkUrl.isNullOrBlank()) return
    Spacer(Modifier.height(4.dp))
    HorizontalDivider()
    Spacer(Modifier.height(4.dp))
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val voskLabel = when (candidate.agentOsVoskBundled) {
            true -> "含离线 Vosk 中文语音包"
            false -> "轻量版（不含离线 Vosk 模型）"
            null -> "大小 ${formatBytes(candidate.agentOsApkSize ?: 0L)}"
        }
        Text(
            text = "容器内悬浮球（AgentOS.apk）· $voskLabel",
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Medium,
        )
        when (syncStatus) {
            GuestAgentOsSyncStatus.Idle -> {
                OutlinedButton(
                    onClick = { onSync(candidate, false) },
                    enabled = hasRunningInstance || hasStoppedRootlessInstance,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        when {
                            hasRunningInstance -> "同步更新容器内 AgentOS"
                            hasStoppedRootlessInstance -> "写入未启动实例队列（下次启动自动更新 AgentOS）"
                            else -> "请先创建容器实例"
                        },
                    )
                }
            }

            GuestAgentOsSyncStatus.Checking -> {
                Text("正在检查容器内已安装的 AgentOS 版本与语音包...", style = MaterialTheme.typography.bodySmall)
            }

            is GuestAgentOsSyncStatus.Downloading -> {
                val label = if (syncStatus.isDelta) {
                    "增量更新（下载 ${formatBytes(syncStatus.downloadedBytes)} / ${formatBytes(syncStatus.totalBytes)}，节省 ${formatBytes(syncStatus.savedBytes)}）"
                } else {
                    "正在下载 AgentOS.apk：${formatBytes(syncStatus.downloadedBytes)} / ${formatBytes(syncStatus.totalBytes)}"
                }
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodySmall,
                )
                if (!syncStatus.note.isNullOrBlank()) {
                    Text(
                        text = syncStatus.note,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (syncStatus.totalBytes > 0L) {
                    LinearProgressIndicator(
                        progress = { (syncStatus.downloadedBytes.toFloat() / syncStatus.totalBytes.toFloat()).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }

            is GuestAgentOsSyncStatus.Patching -> {
                Text(
                    text = "正在本地还原并校验 AgentOS.apk（${formatBytes(syncStatus.processedBytes)} / ${formatBytes(syncStatus.totalBytes)}）...",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (syncStatus.totalBytes > 0L) {
                    LinearProgressIndicator(
                        progress = { (syncStatus.processedBytes.toFloat() / syncStatus.totalBytes.toFloat()).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }

            GuestAgentOsSyncStatus.Installing -> {
                Text(
                    if (hasRunningInstance) "正在推送并安装到运行中的容器..." else "正在写入未启动实例的离线待装队列...",
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            is GuestAgentOsSyncStatus.BlockedVoskLoss -> {
                Text(
                    text = "已拦截覆盖：容器内当前 AgentOS 含有离线 Vosk 中文语音包，而本次 Release 的 AgentOS.apk 不含离线模型，直接覆盖会导致离线中文语音识别不可用。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                OutlinedButton(
                    onClick = { onSync(syncStatus.candidate, true) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("仍要强制覆盖为轻量版")
                }
            }

            is GuestAgentOsSyncStatus.Success -> {
                Text(
                    text = syncStatus.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            is GuestAgentOsSyncStatus.Error -> {
                Text(
                    text = syncStatus.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                OutlinedButton(
                    onClick = { onSync(candidate, false) },
                    enabled = hasRunningInstance || hasStoppedRootlessInstance,
                ) {
                    Text("重试同步 AgentOS")
                }
            }
        }
    }
}

private fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "未知大小"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format("%.1f KB", kb)
    val mb = kb / 1024.0
    return String.format("%.1f MB", mb)
}