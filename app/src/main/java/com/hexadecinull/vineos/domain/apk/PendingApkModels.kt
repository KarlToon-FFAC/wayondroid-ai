package com.hexadecinull.vineos.domain.apk

import java.io.File
import kotlinx.serialization.Serializable

@Serializable
enum class PendingApkStatus {
    PENDING,
    INSTALLING,
    INSTALLED,
    FAILED,
}

@Serializable
data class PendingApkEntry(
    val id: String,
    val appName: String,
    val packageName: String,
    val versionName: String,
    val versionCode: Long,
    val sizeBytes: Long,
    val sha256: String,
    val apkFileName: String,
    val addedAtMs: Long,
    val status: PendingApkStatus = PendingApkStatus.PENDING,
    val errorMessage: String? = null,
    val allowDowngrade: Boolean = false,
    val isAgentOs: Boolean = false,
    val hasVoskBundle: Boolean? = null,
    val allowSlimDowngrade: Boolean = false,
)

data class EnqueueResult(
    val entry: PendingApkEntry,
    val replacedExisting: Boolean,
)

data class InstanceApkQueueSummary(
    val entries: List<PendingApkEntry> = emptyList(),
) {
    val pendingCount: Int get() = entries.count { it.status == PendingApkStatus.PENDING }
    val installingCount: Int get() = entries.count { it.status == PendingApkStatus.INSTALLING }
    val failedCount: Int get() = entries.count { it.status == PendingApkStatus.FAILED }
    val installedCount: Int get() = entries.count { it.status == PendingApkStatus.INSTALLED }
    val activePendingCount: Int get() = pendingCount + installingCount
    val hasVisibleBadge: Boolean get() = activePendingCount > 0 || failedCount > 0
}

data class ParsedApkMetadata(
    val displayFileName: String,
    val tempFile: File,
    val appName: String,
    val packageName: String,
    val versionName: String,
    val versionCode: Long,
    val sizeBytes: Long,
    val sha256: String,
)

enum class ApkInstallExecutionMode {
    ONLINE_IMMEDIATE,
    OFFLINE_QUEUED,
}

data class SingleApkActionResult(
    val appName: String,
    val packageName: String,
    val mode: ApkInstallExecutionMode,
    val success: Boolean,
    val replacedExisting: Boolean = false,
    val message: String,
)

data class AutoInstallResultEvent(
    val instanceId: String,
    val installedCount: Int,
    val failedCount: Int,
    val summaryMessage: String,
)
