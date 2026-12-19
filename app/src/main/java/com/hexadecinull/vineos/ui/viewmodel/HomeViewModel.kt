package com.hexadecinull.vineos.ui.viewmodel

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hexadecinull.vineos.data.models.VMInstance
import com.hexadecinull.vineos.data.models.VMStatus
import com.hexadecinull.vineos.data.repository.InstanceRepository
import com.hexadecinull.vineos.domain.VineVMManager
import com.hexadecinull.vineos.domain.apk.InstanceApkInstallManager
import com.hexadecinull.vineos.domain.apk.InstanceApkQueueSummary
import com.hexadecinull.vineos.domain.apk.LocalApkInspector
import com.hexadecinull.vineos.domain.apk.ParsedApkMetadata
import com.hexadecinull.vineos.domain.apk.SingleApkActionResult
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ApkInstallDialogState(
    val instanceId: String,
    val isParsingSelection: Boolean = false,
    val selectedApks: List<ParsedApkMetadata> = emptyList(),
    val parseErrors: List<String> = emptyList(),
    val isExecuting: Boolean = false,
    val executionResults: List<SingleApkActionResult> = emptyList(),
    val retryingEntryId: String? = null,
)

data class HomeUiState(
    val instances: List<VMInstance> = emptyList(),
    val apkQueues: Map<String, InstanceApkQueueSummary> = emptyMap(),
    val isLoading: Boolean = true,
    val error: String? = null,
    val snackbarMessage: String? = null,
)

@HiltViewModel
class HomeViewModel @Inject constructor(
    private val instanceRepo: InstanceRepository,
    private val vmManager: VineVMManager,
    private val apkInstallManager: InstanceApkInstallManager,
    private val localApkInspector: LocalApkInspector,
) : ViewModel() {

    private val errorFlow = MutableStateFlow<String?>(null)
    private val snackbarFlow = MutableStateFlow<String?>(null)

    private val _apkDialogState = MutableStateFlow<ApkInstallDialogState?>(null)
    val apkDialogState: StateFlow<ApkInstallDialogState?> = _apkDialogState.asStateFlow()

    val uiState: StateFlow<HomeUiState> = combine(
        instanceRepo.observeAll(),
        apkInstallManager.queues,
        errorFlow,
        snackbarFlow,
    ) { instances, queues, error, snackbar ->
        HomeUiState(
            instances = instances,
            apkQueues = queues,
            isLoading = false,
            error = error,
            snackbarMessage = snackbar,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(),
        initialValue = HomeUiState(),
    )

    val hostSupports32bit: Boolean get() = vmManager.hostSupports32bit

    init {
        apkInstallManager.ensureStarted()
        viewModelScope.launch {
            instanceRepo.observeAll().collect { instances ->
                apkInstallManager.refreshAll(instances)
            }
        }
        viewModelScope.launch {
            apkInstallManager.autoInstallEvents.collect { event ->
                val instanceName = uiState.value.instances.firstOrNull { it.id == event.instanceId }?.name
                val prefix = if (!instanceName.isNullOrBlank()) "「$instanceName」" else ""
                snackbarFlow.value = "$prefix${event.summaryMessage}"
            }
        }
    }

    fun launchInstance(instance: VMInstance) {
        viewModelScope.launch {
            instanceRepo.updateStatus(instance.id, VMStatus.BOOTING)
            instanceRepo.touchLastUsed(instance.id)
            vmManager.startInstance(instance)
        }
    }

    fun pauseInstance(instance: VMInstance) {
        vmManager.pauseInstance(instance.id)
    }

    fun resumeInstance(instance: VMInstance) {
        vmManager.resumeInstance(instance.id)
    }

    fun stopInstance(instance: VMInstance) {
        viewModelScope.launch {
            vmManager.stopInstance(instance)
            instanceRepo.updateStatus(instance.id, VMStatus.STOPPED)
        }
    }

    fun deleteInstance(instance: VMInstance) {
        viewModelScope.launch {
            if (instance.status != VMStatus.STOPPED) {
                vmManager.killInstance(instance.id)
            }
            vmManager.deleteInstanceFiles(instance)
            instanceRepo.delete(instance)
        }
    }

    fun openApkDialog(instance: VMInstance) {
        cleanupCurrentDialogTempFiles()
        _apkDialogState.value = ApkInstallDialogState(instanceId = instance.id)
        apkInstallManager.refreshQueue(instance.id, java.io.File(instance.storagePath))
    }

    fun dismissApkDialog() {
        cleanupCurrentDialogTempFiles()
        _apkDialogState.value = null
    }

    fun onApkUrisSelected(uris: List<Uri>) {
        if (uris.isEmpty()) return
        val current = _apkDialogState.value ?: return
        if (current.isExecuting) return
        viewModelScope.launch {
            _apkDialogState.update { it?.copy(isParsingSelection = true, parseErrors = emptyList(), executionResults = emptyList()) }
            val parsed = mutableListOf<ParsedApkMetadata>()
            val errors = mutableListOf<String>()
            for (uri in uris) {
                val res = localApkInspector.inspectUri(uri)
                res.fold(
                    onSuccess = { parsed.add(it) },
                    onFailure = { err -> errors.add(err.message ?: "无法解析所选 APK 文件") },
                )
            }
            _apkDialogState.update { state ->
                if (state == null) {
                    localApkInspector.cleanupTempFiles(parsed.map { it.tempFile })
                    null
                } else {
                    val existingByPkg = state.selectedApks.associateBy { it.packageName }.toMutableMap()
                    val replacedTempFiles = mutableListOf<java.io.File>()
                    for (item in parsed) {
                        val old = existingByPkg.put(item.packageName, item)
                        if (old != null) replacedTempFiles.add(old.tempFile)
                    }
                    if (replacedTempFiles.isNotEmpty()) {
                        localApkInspector.cleanupTempFiles(replacedTempFiles)
                    }
                    state.copy(
                        isParsingSelection = false,
                        selectedApks = existingByPkg.values.toList(),
                        parseErrors = errors,
                    )
                }
            }
        }
    }

    fun removeSelectedApk(apk: ParsedApkMetadata) {
        localApkInspector.cleanupTempFiles(listOf(apk.tempFile))
        _apkDialogState.update { state ->
            state?.copy(selectedApks = state.selectedApks.filterNot { it.tempFile == apk.tempFile })
        }
    }

    fun confirmInstallOrEnqueue(instance: VMInstance) {
        val state = _apkDialogState.value ?: return
        if (state.isExecuting || state.selectedApks.isEmpty()) return
        val toProcess = state.selectedApks
        viewModelScope.launch {
            _apkDialogState.update { it?.copy(isExecuting = true, executionResults = emptyList(), parseErrors = emptyList()) }
            val results = mutableListOf<SingleApkActionResult>()
            for (apk in toProcess) {
                results.add(apkInstallManager.installOrEnqueue(instance, apk))
            }
            localApkInspector.cleanupTempFiles(toProcess.map { it.tempFile })
            _apkDialogState.update { current ->
                current?.copy(
                    isExecuting = false,
                    selectedApks = emptyList(),
                    executionResults = results,
                )
            }
            val okCount = results.count { it.success }
            val failCount = results.size - okCount
            if (okCount > 0) {
                val allOffline = results.filter { it.success }.all {
                    it.mode == com.hexadecinull.vineos.domain.apk.ApkInstallExecutionMode.OFFLINE_QUEUED
                }
                snackbarFlow.value = if (allOffline) {
                    if (failCount == 0) {
                        "已将 $okCount 个 APK 写入「${instance.name}」待装队列，下次启动时自动静默安装"
                    } else {
                        "已写入 $okCount 个 APK 到「${instance.name}」待装队列，$failCount 个失败"
                    }
                } else {
                    if (failCount == 0) {
                        "已直接安装 $okCount 个 APK 到「${instance.name}」"
                    } else {
                        "已直接安装 $okCount 个 APK 到「${instance.name}」，$failCount 个失败"
                    }
                }
            }
        }
    }

    fun removeQueuedEntry(instance: VMInstance, entryId: String) {
        viewModelScope.launch {
            apkInstallManager.removeEntry(instance, entryId)
        }
    }

    fun clearFinishedQueue(instance: VMInstance) {
        viewModelScope.launch {
            apkInstallManager.clearFinished(instance)
        }
    }

    fun retryFailedEntry(instance: VMInstance, entryId: String) {
        viewModelScope.launch {
            _apkDialogState.update { it?.copy(retryingEntryId = entryId) }
            val result = apkInstallManager.retryFailedEntry(instance, entryId)
            _apkDialogState.update { it?.copy(retryingEntryId = null) }
            result.fold(
                onSuccess = { msg -> snackbarFlow.value = msg },
                onFailure = { err -> snackbarFlow.value = err.message ?: "重试失败" },
            )
        }
    }

    fun clearError() {
        errorFlow.value = null
    }

    fun clearSnackbar() {
        snackbarFlow.value = null
    }

    override fun onCleared() {
        cleanupCurrentDialogTempFiles()
        super.onCleared()
    }

    private fun cleanupCurrentDialogTempFiles() {
        val files = _apkDialogState.value?.selectedApks?.map { it.tempFile }.orEmpty()
        if (files.isNotEmpty()) {
            localApkInspector.cleanupTempFiles(files)
        }
    }
}
