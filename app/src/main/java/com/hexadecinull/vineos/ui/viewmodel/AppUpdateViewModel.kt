package com.hexadecinull.vineos.ui.viewmodel

import android.content.Context
import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hexadecinull.vineos.BuildConfig
import com.hexadecinull.vineos.data.repository.InstanceRepository
import com.hexadecinull.vineos.domain.VineVMManager
import com.hexadecinull.vineos.domain.apk.InstanceApkInstallManager
import java.io.File
import kotlinx.coroutines.flow.first
import com.hexadecinull.vineos.update.AgentOsSyncDecision
import com.hexadecinull.vineos.update.AgentOsSyncPlanner
import com.hexadecinull.vineos.update.ApkVerifier
import com.hexadecinull.vineos.update.AppUpdateManager
import com.hexadecinull.vineos.update.AppUpdateUiState
import com.hexadecinull.vineos.update.DownloadOutcome
import com.hexadecinull.vineos.update.GuestAgentOsSyncStatus
import com.hexadecinull.vineos.update.HostUpdateStatus
import com.hexadecinull.vineos.update.ReleaseCandidate
import com.hexadecinull.vineos.update.UpdateAvailability
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

@HiltViewModel
class AppUpdateViewModel @Inject constructor(
    private val updateManager: AppUpdateManager,
    private val vmManager: VineVMManager,
    private val instanceRepo: InstanceRepository,
    private val apkInstallManager: InstanceApkInstallManager,
) : ViewModel() {
    private val _uiState = MutableStateFlow(
        AppUpdateUiState(
            currentVersionName = BuildConfig.VERSION_NAME,
            currentVersionCode = BuildConfig.VERSION_CODE,
            currentCommitSha = BuildConfig.GIT_COMMIT_SHA,
            installedCertShortFingerprint = updateManager.getInstalledCertShortFingerprint(),
            hasRunningInstance = vmManager.runningInstanceIds().isNotEmpty(),
        ),
    )
    val uiState: StateFlow<AppUpdateUiState> = _uiState.asStateFlow()

    private var downloadJob: Job? = null
    private var guestSyncJob: Job? = null

    init {
        viewModelScope.launch {
            instanceRepo.observeAll().collect { instances ->
                val runningIds = vmManager.runningInstanceIds().toSet()
                val hasRunning = runningIds.isNotEmpty()
                val hasStoppedRootless = instances.any { it.id !in runningIds && vmManager.isRootless(it.id) }
                _uiState.update {
                    it.copy(
                        hasRunningInstance = hasRunning,
                        hasStoppedRootlessInstance = hasStoppedRootless,
                    )
                }
            }
        }
    }

    fun refreshEnvironment() {
        val hasRunning = vmManager.runningInstanceIds().isNotEmpty()
        _uiState.update { state ->
            val updatedHost = when (val host = state.hostStatus) {
                is HostUpdateStatus.ReadyToInstall -> host.copy(
                    needsInstallPermission = !updateManager.canRequestPackageInstalls(),
                )
                else -> host
            }
            state.copy(
                hasRunningInstance = hasRunning,
                hostStatus = updatedHost,
            )
        }
    }

    fun checkForUpdate() {
        downloadJob?.cancel()
        _uiState.update {
            it.copy(
                hostStatus = HostUpdateStatus.Checking,
                hasRunningInstance = vmManager.runningInstanceIds().isNotEmpty(),
            )
        }
        viewModelScope.launch {
            val result = updateManager.checkForUpdate()
            result.fold(
                onSuccess = { outcome ->
                    val status = when (outcome.availability) {
                        UpdateAvailability.UPDATE_AVAILABLE -> HostUpdateStatus.Available(outcome.candidate)
                        UpdateAvailability.UP_TO_DATE,
                        UpdateAvailability.UNKNOWN_VERSION,
                        -> HostUpdateStatus.UpToDate(outcome.candidate)
                    }
                    _uiState.update { it.copy(hostStatus = status) }
                },
                onFailure = { error ->
                    _uiState.update {
                        it.copy(
                            hostStatus = HostUpdateStatus.Error(
                                error.message ?: "检查更新失败，请检查网络连接",
                            ),
                        )
                    }
                },
            )
        }
    }

    fun startHostDownload(candidate: ReleaseCandidate) {
        downloadJob?.cancel()
        _uiState.update {
            it.copy(
                hostStatus = HostUpdateStatus.Downloading(
                    latest = candidate,
                    downloadedBytes = 0L,
                    totalBytes = candidate.hostApkSize,
                ),
            )
        }
        downloadJob = viewModelScope.launch {
            try {
                val outcome = updateManager.downloadAndVerifyHostApk(candidate) { downloaded, total ->
                    _uiState.update { state ->
                        if (state.hostStatus is HostUpdateStatus.Downloading) {
                            state.copy(
                                hostStatus = HostUpdateStatus.Downloading(
                                    latest = candidate,
                                    downloadedBytes = downloaded,
                                    totalBytes = total,
                                ),
                            )
                        } else {
                            state
                        }
                    }
                }
                when (outcome) {
                    is DownloadOutcome.Ready -> {
                        _uiState.update {
                            it.copy(
                                hostStatus = HostUpdateStatus.ReadyToInstall(
                                    latest = candidate,
                                    apkFile = outcome.apkFile,
                                    needsInstallPermission = !updateManager.canRequestPackageInstalls(),
                                ),
                            )
                        }
                    }
                    is DownloadOutcome.SignatureConflict -> {
                        _uiState.update {
                            it.copy(
                                hostStatus = HostUpdateStatus.SignatureConflict(
                                    latest = candidate,
                                    installedCertSha256 = outcome.installedCertSha256,
                                    apkCertSha256 = outcome.apkCertSha256,
                                ),
                            )
                        }
                    }
                }
            } catch (_: CancellationException) {
                _uiState.update { it.copy(hostStatus = HostUpdateStatus.Available(candidate)) }
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(hostStatus = HostUpdateStatus.Error(t.message ?: "下载或校验安装包失败"))
                }
            }
        }
    }

    fun cancelHostDownload() {
        downloadJob?.cancel()
    }

    fun buildInstallOrPermissionIntent(): Intent? {
        val status = _uiState.value.hostStatus as? HostUpdateStatus.ReadyToInstall ?: return null
        return if (updateManager.canRequestPackageInstalls()) {
            updateManager.createInstallIntent(status.apkFile)
        } else {
            updateManager.createUnknownSourcesIntent()
        }
    }

    fun launchInstallOrPermission(context: Context) {
        val intent = buildInstallOrPermissionIntent() ?: return
        runCatching { context.startActivity(intent) }.onFailure { error ->
            _uiState.update {
                it.copy(hostStatus = HostUpdateStatus.Error("无法拉起系统安装器：${error.message}"))
            }
        }
    }

    fun syncGuestAgentOs(candidate: ReleaseCandidate, allowSlimDowngrade: Boolean = false) {
        guestSyncJob?.cancel()
        if (candidate.agentOsApkUrl.isNullOrBlank()) {
            _uiState.update {
                it.copy(guestSyncStatus = GuestAgentOsSyncStatus.Error("该 Release 未附带 AgentOS.apk"))
            }
            return
        }

        guestSyncJob = viewModelScope.launch {
            _uiState.update { it.copy(guestSyncStatus = GuestAgentOsSyncStatus.Checking) }
            try {
                val runningIds = vmManager.runningInstanceIds().filter { vmManager.isRootless(it) }
                val allInstances = runCatching { instanceRepo.observeAll().first() }.getOrDefault(emptyList())
                val stoppedRootless = allInstances.filter { it.id !in runningIds && vmManager.isRootless(it.id) }

                if (runningIds.isEmpty() && stoppedRootless.isEmpty()) {
                    _uiState.update {
                        it.copy(guestSyncStatus = GuestAgentOsSyncStatus.Error("当前没有可用的 rootless 容器实例，请先创建一个实例"))
                    }
                    return@launch
                }

                val rootlessStorageDirs = allInstances
                    .filter { vmManager.isRootless(it.id) }
                    .map { File(it.storagePath) }
                val downloadResult = updateManager.downloadAndVerifyAgentOsApkWithDelta(
                    candidate = candidate,
                    instanceStorageDirs = rootlessStorageDirs,
                    onDownloadProgress = { downloaded, total, isDelta, savedBytes, note ->
                        _uiState.update {
                            it.copy(
                                guestSyncStatus = GuestAgentOsSyncStatus.Downloading(
                                    downloadedBytes = downloaded,
                                    totalBytes = total,
                                    isDelta = isDelta,
                                    savedBytes = savedBytes,
                                    note = note,
                                ),
                            )
                        }
                    },
                    onPatchProgress = { processed, total ->
                        _uiState.update {
                            it.copy(
                                guestSyncStatus = GuestAgentOsSyncStatus.Patching(
                                    processedBytes = processed,
                                    totalBytes = total,
                                ),
                            )
                        }
                    },
                )
                val apkFile = downloadResult.apkFile
                val deltaSummary = if (downloadResult.usedDelta) {
                    "（增量下载 ${formatCompactSize(downloadResult.downloadedBytes)}，节省 ${formatCompactSize(downloadResult.savedBytes)}）"
                } else {
                    ""
                }
                val inspected = ApkVerifier.inspectAgentOsApk(apkFile).copy(
                    versionCode = candidate.agentOsVersionCode,
                    versionName = candidate.agentOsVersionName,
                )

                if (runningIds.isNotEmpty()) {
                    val instanceId = runningIds.first()
                    val guestInfo = vmManager.inspectGuestAgentOs(instanceId)
                    when (val decision = AgentOsSyncPlanner.decide(guestInfo, inspected, allowSlimDowngrade)) {
                        is AgentOsSyncDecision.BlockedWouldLoseVosk -> {
                            _uiState.update {
                                it.copy(
                                    guestSyncStatus = GuestAgentOsSyncStatus.BlockedVoskLoss(
                                        candidate = candidate,
                                        guestInfo = guestInfo,
                                    ),
                                )
                            }
                            return@launch
                        }
                        is AgentOsSyncDecision.AlreadyUpToDate -> {
                            val queuedStopped = enqueueForStoppedInstances(
                                stoppedInstances = stoppedRootless,
                                apkFile = apkFile,
                                versionName = candidate.agentOsVersionName ?: candidate.versionName ?: "-",
                                versionCode = (candidate.agentOsVersionCode ?: 0).toLong(),
                                hasVoskBundle = inspected.hasVoskBundle,
                                allowSlimDowngrade = allowSlimDowngrade,
                            )
                            val suffix = if (queuedStopped > 0) "；并已写入 $queuedStopped 个未启动实例待装队列" else ""
                            _uiState.update {
                                it.copy(
                                    guestSyncStatus = GuestAgentOsSyncStatus.Success(
                                        "运行中容器的 AgentOS 已是最新（versionCode ${decision.installedVersionCode}）$suffix",
                                    ),
                                )
                            }
                            return@launch
                        }
                        is AgentOsSyncDecision.ProceedInstall -> {
                            _uiState.update { it.copy(guestSyncStatus = GuestAgentOsSyncStatus.Installing) }
                            val installRes = vmManager.installGuestAgentOsApk(instanceId, apkFile)
                            installRes.fold(
                                onSuccess = { msg ->
                                    val queuedStopped = enqueueForStoppedInstances(
                                        stoppedInstances = stoppedRootless,
                                        apkFile = apkFile,
                                        versionName = candidate.agentOsVersionName ?: candidate.versionName ?: "-",
                                        versionCode = (candidate.agentOsVersionCode ?: 0).toLong(),
                                        hasVoskBundle = inspected.hasVoskBundle,
                                        allowSlimDowngrade = allowSlimDowngrade,
                                    )
                                    val suffix = if (queuedStopped > 0) "，并已写入 $queuedStopped 个未启动实例待装队列" else ""
                                    _uiState.update {
                                        it.copy(guestSyncStatus = GuestAgentOsSyncStatus.Success("$msg$suffix$deltaSummary"))
                                    }
                                },
                                onFailure = { err ->
                                    _uiState.update {
                                        it.copy(
                                            guestSyncStatus = GuestAgentOsSyncStatus.Error(
                                                err.message ?: "容器内 AgentOS 安装失败",
                                            ),
                                        )
                                    }
                                },
                            )
                        }
                    }
                } else {
                    // Offline path: check Vosk protection against stopped instances' rootless/data/app
                    if (!allowSlimDowngrade && !inspected.hasVoskBundle) {
                        val voskInstance = stoppedRootless
                            .map { apkInstallManager.inspectOfflineGuestAgentOs(File(it.storagePath)) }
                            .firstOrNull { it.installed && it.hasVoskBundle }
                        if (voskInstance != null) {
                            _uiState.update {
                                it.copy(
                                    guestSyncStatus = GuestAgentOsSyncStatus.BlockedVoskLoss(
                                        candidate = candidate,
                                        guestInfo = voskInstance,
                                    ),
                                )
                            }
                            return@launch
                        }
                    }
                    _uiState.update { it.copy(guestSyncStatus = GuestAgentOsSyncStatus.Installing) }
                    val queuedCount = enqueueForStoppedInstances(
                        stoppedInstances = stoppedRootless,
                        apkFile = apkFile,
                        versionName = candidate.agentOsVersionName ?: candidate.versionName ?: "-",
                        versionCode = (candidate.agentOsVersionCode ?: 0).toLong(),
                        hasVoskBundle = inspected.hasVoskBundle,
                        allowSlimDowngrade = allowSlimDowngrade,
                    )
                    if (queuedCount > 0) {
                        _uiState.update {
                            it.copy(
                                guestSyncStatus = GuestAgentOsSyncStatus.Success(
                                    "已将最新版 AgentOS.apk 写入 $queuedCount 个未启动实例的待装队列，下次启动实例时将自动静默更新$deltaSummary",
                                ),
                            )
                        }
                    } else {
                        _uiState.update {
                            it.copy(guestSyncStatus = GuestAgentOsSyncStatus.Error("写入未启动实例待装队列失败"))
                        }
                    }
                }
            } catch (_: CancellationException) {
                _uiState.update { it.copy(guestSyncStatus = GuestAgentOsSyncStatus.Idle) }
            } catch (t: Throwable) {
                _uiState.update {
                    it.copy(
                        guestSyncStatus = GuestAgentOsSyncStatus.Error(
                            t.message ?: "同步容器内 AgentOS 失败",
                        ),
                    )
                }
            }
        }
    }

    private suspend fun enqueueForStoppedInstances(
        stoppedInstances: List<com.hexadecinull.vineos.data.models.VMInstance>,
        apkFile: File,
        versionName: String,
        versionCode: Long,
        hasVoskBundle: Boolean,
        allowSlimDowngrade: Boolean,
    ): Int {
        var count = 0
        for (inst in stoppedInstances) {
            val res = apkInstallManager.enqueueAgentOsApk(
                instance = inst,
                apkFile = apkFile,
                versionName = versionName,
                versionCode = versionCode,
                hasVoskBundle = hasVoskBundle,
                allowSlimDowngrade = allowSlimDowngrade,
            )
            if (res.isSuccess) count++
        }
        return count
    }

    private fun formatCompactSize(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format("%.1f KB", kb)
        return String.format("%.1f MB", kb / 1024.0)
    }
}
