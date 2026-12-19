package com.hexadecinull.vineos.update

import java.io.File
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class GitHubReleaseDto(
    @SerialName("tag_name") val tagName: String = "",
    val name: String = "",
    val body: String = "",
    val draft: Boolean = false,
    val prerelease: Boolean = false,
    @SerialName("published_at") val publishedAt: String = "",
    @SerialName("html_url") val htmlUrl: String = "",
    val assets: List<GitHubAssetDto> = emptyList(),
)

@Serializable
data class GitHubAssetDto(
    val name: String = "",
    val size: Long = 0L,
    val digest: String? = null,
    @SerialName("browser_download_url") val browserDownloadUrl: String = "",
)

data class BuildInfoMetadata(
    val versionCode: Int? = null,
    val versionName: String? = null,
    val voiceVersionName: String? = null,
    val commitSha: String? = null,
    val signingCertSha256: String? = null,
    val voiceSigningCertSha256: String? = null,
    val agentOsVersionCode: Int? = null,
    val agentOsVersionName: String? = null,
    val agentOsVoskBundled: Boolean? = null,
)

data class ReleaseCandidate(
    val tagName: String,
    val title: String,
    val notes: String,
    val publishedAt: String,
    val htmlUrl: String,
    val isPrerelease: Boolean,
    val hostApkName: String,
    val hostApkUrl: String,
    val hostApkSize: Long,
    val hostApkSha256: String? = null,
    val buildInfoUrl: String? = null,
    val sha256SumsUrl: String? = null,
    val agentOsApkName: String? = null,
    val agentOsApkUrl: String? = null,
    val agentOsApkSize: Long? = null,
    val agentOsApkSha256: String? = null,
    val agentOsDeltaManifestUrl: String? = null,
    val agentOsDeltaAssetUrls: Map<String, String> = emptyMap(),
    val agentOsDeltaAssetSha256s: Map<String, String> = emptyMap(),
    val versionCode: Int? = null,
    val versionName: String? = null,
    val commitSha: String? = null,
    val signingCertSha256: String? = null,
    val agentOsVersionCode: Int? = null,
    val agentOsVersionName: String? = null,
    val agentOsVoskBundled: Boolean? = null,
)

enum class UpdateAvailability {
    UP_TO_DATE,
    UPDATE_AVAILABLE,
    UNKNOWN_VERSION,
}

sealed interface SignatureCheckResult {
    data class Compatible(
        val packageName: String,
        val certSha256: String,
    ) : SignatureCheckResult

    data class SignatureMismatch(
        val packageName: String,
        val installedCertSha256: String,
        val apkCertSha256: String,
    ) : SignatureCheckResult

    data class PackageNameMismatch(
        val installedPackageName: String,
        val apkPackageName: String,
    ) : SignatureCheckResult

    data class InvalidApk(
        val reason: String,
    ) : SignatureCheckResult
}

data class GuestAgentOsInfo(
    val installed: Boolean,
    val versionCode: Int? = null,
    val versionName: String? = null,
    val apkPath: String? = null,
    val apkSizeBytes: Long? = null,
    val hasVoskBundle: Boolean = false,
)

data class CandidateAgentOsInfo(
    val versionCode: Int? = null,
    val versionName: String? = null,
    val apkSizeBytes: Long = 0L,
    val hasVoskBundle: Boolean = false,
)

sealed interface AgentOsSyncDecision {
    data class ProceedInstall(
        val reason: String,
    ) : AgentOsSyncDecision

    data class AlreadyUpToDate(
        val installedVersionCode: Int?,
        val candidateVersionCode: Int?,
    ) : AgentOsSyncDecision

    data class BlockedWouldLoseVosk(
        val installedSizeBytes: Long?,
        val candidateSizeBytes: Long,
    ) : AgentOsSyncDecision
}

sealed interface HostUpdateStatus {
    data object Idle : HostUpdateStatus
    data object Checking : HostUpdateStatus
    data class UpToDate(val latest: ReleaseCandidate) : HostUpdateStatus
    data class Available(val latest: ReleaseCandidate) : HostUpdateStatus
    data class Downloading(
        val latest: ReleaseCandidate,
        val downloadedBytes: Long,
        val totalBytes: Long,
    ) : HostUpdateStatus
    data class Verifying(val latest: ReleaseCandidate) : HostUpdateStatus
    data class ReadyToInstall(
        val latest: ReleaseCandidate,
        val apkFile: File,
        val needsInstallPermission: Boolean,
    ) : HostUpdateStatus
    data class SignatureConflict(
        val latest: ReleaseCandidate,
        val installedCertSha256: String,
        val apkCertSha256: String,
    ) : HostUpdateStatus
    data class Error(val message: String) : HostUpdateStatus
}

sealed interface GuestAgentOsSyncStatus {
    data object Idle : GuestAgentOsSyncStatus
    data object Checking : GuestAgentOsSyncStatus
    data class Downloading(
        val downloadedBytes: Long,
        val totalBytes: Long,
        val isDelta: Boolean = false,
        val savedBytes: Long = 0L,
        val note: String? = null,
    ) : GuestAgentOsSyncStatus
    data class Patching(
        val processedBytes: Long,
        val totalBytes: Long,
    ) : GuestAgentOsSyncStatus
    data object Installing : GuestAgentOsSyncStatus
    data class BlockedVoskLoss(
        val candidate: ReleaseCandidate,
        val guestInfo: GuestAgentOsInfo,
    ) : GuestAgentOsSyncStatus
    data class Success(val message: String) : GuestAgentOsSyncStatus
    data class Error(val message: String) : GuestAgentOsSyncStatus
}

data class AppUpdateUiState(
    val currentVersionName: String,
    val currentVersionCode: Int,
    val currentCommitSha: String,
    val installedCertShortFingerprint: String,
    val hostStatus: HostUpdateStatus = HostUpdateStatus.Idle,
    val guestSyncStatus: GuestAgentOsSyncStatus = GuestAgentOsSyncStatus.Idle,
    val hasRunningInstance: Boolean = false,
    val hasStoppedRootlessInstance: Boolean = false,
)
