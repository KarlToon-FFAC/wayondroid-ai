package com.hexadecinull.vineos.domain.apk

import com.hexadecinull.vineos.data.models.VMInstance
import com.hexadecinull.vineos.data.models.VMStatus
import com.hexadecinull.vineos.domain.InstanceProvisioner
import com.hexadecinull.vineos.domain.VineVMManager
import com.hexadecinull.vineos.update.AgentOsSyncDecision
import com.hexadecinull.vineos.update.AgentOsSyncPlanner
import com.hexadecinull.vineos.update.CandidateAgentOsInfo
import com.hexadecinull.vineos.update.GuestAgentOsInfo
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

@Singleton
class InstanceApkInstallManager private constructor(
    private val vmManager: VineVMManager,
    private val provisioner: InstanceProvisioner,
    private val queueStore: PendingApkQueueStore,
    private val ioDispatcher: CoroutineDispatcher,
) {
    @Inject
    constructor(
        vmManager: VineVMManager,
        provisioner: InstanceProvisioner,
        queueStore: PendingApkQueueStore,
    ) : this(vmManager, provisioner, queueStore, Dispatchers.IO)

    private val scope = CoroutineScope(ioDispatcher + SupervisorJob())
    private val started = AtomicBoolean(false)
    private val drainLocks = ConcurrentHashMap<String, Mutex>()

    private val _queues = MutableStateFlow<Map<String, InstanceApkQueueSummary>>(emptyMap())
    val queues: StateFlow<Map<String, InstanceApkQueueSummary>> = _queues.asStateFlow()

    private val _autoInstallEvents = MutableSharedFlow<AutoInstallResultEvent>(extraBufferCapacity = 16)
    val autoInstallEvents: SharedFlow<AutoInstallResultEvent> = _autoInstallEvents.asSharedFlow()

    fun ensureStarted() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            vmManager.instanceBootedEvents.collect { instanceId ->
                launch {
                    drainPendingQueueForBootedInstance(instanceId)
                }
            }
        }
    }

    fun refreshQueue(instanceId: String, instanceDir: File = provisioner.instanceDir(instanceId)) {
        val summary = queueStore.getSummary(instanceDir)
        _queues.update { current -> current + (instanceId to summary) }
    }

    suspend fun refreshAll(instances: List<VMInstance>) = withContext(ioDispatcher) {
        val map = buildMap {
            for (instance in instances) {
                put(instance.id, queueStore.getSummary(File(instance.storagePath)))
            }
        }
        _queues.value = map
    }

    suspend fun installOrEnqueue(
        instance: VMInstance,
        apk: ParsedApkMetadata,
        allowDowngrade: Boolean = false,
    ): SingleApkActionResult = withContext(ioDispatcher) {
        if (!vmManager.isRootless(instance.id)) {
            return@withContext SingleApkActionResult(
                appName = apk.appName,
                packageName = apk.packageName,
                mode = ApkInstallExecutionMode.OFFLINE_QUEUED,
                success = false,
                message = "仅支持向 rootless 容器安装 APK",
            )
        }
        val isRunning = vmManager.statusFlow(instance.id).value == VMStatus.RUNNING
        if (isRunning) {
            val res = vmManager.installGuestApk(
                instanceId = instance.id,
                apkFile = apk.tempFile,
                allowDowngrade = allowDowngrade,
                launchAgentOsAfterInstall = apk.packageName == AgentOsSyncPlanner.AGENT_OS_PACKAGE,
            )
            res.fold(
                onSuccess = { msg ->
                    SingleApkActionResult(
                        appName = apk.appName,
                        packageName = apk.packageName,
                        mode = ApkInstallExecutionMode.ONLINE_IMMEDIATE,
                        success = true,
                        message = "已直接安装到「${instance.name}」：$msg",
                    )
                },
                onFailure = { err ->
                    SingleApkActionResult(
                        appName = apk.appName,
                        packageName = apk.packageName,
                        mode = ApkInstallExecutionMode.ONLINE_IMMEDIATE,
                        success = false,
                        message = err.message ?: "安装失败",
                    )
                },
            )
        } else {
            runCatching {
                val instanceDir = File(instance.storagePath)
                val enqueued = queueStore.enqueue(
                    instanceDir = instanceDir,
                    sourceApk = apk.tempFile,
                    appName = apk.appName,
                    packageName = apk.packageName,
                    versionName = apk.versionName,
                    versionCode = apk.versionCode,
                    sha256 = apk.sha256,
                    allowDowngrade = allowDowngrade,
                    isAgentOs = apk.packageName == AgentOsSyncPlanner.AGENT_OS_PACKAGE,
                )
                refreshQueue(instance.id, instanceDir)
                val replaceSuffix = if (enqueued.replacedExisting) "（已替换同包名旧待装项）" else ""
                SingleApkActionResult(
                    appName = apk.appName,
                    packageName = apk.packageName,
                    mode = ApkInstallExecutionMode.OFFLINE_QUEUED,
                    success = true,
                    replacedExisting = enqueued.replacedExisting,
                    message = "已写入「${instance.name}」待装队列$replaceSuffix，下次启动时将自动静默安装",
                )
            }.getOrElse { err ->
                SingleApkActionResult(
                    appName = apk.appName,
                    packageName = apk.packageName,
                    mode = ApkInstallExecutionMode.OFFLINE_QUEUED,
                    success = false,
                    message = err.message ?: "写入离线待装队列失败",
                )
            }
        }
    }

    suspend fun enqueueAgentOsApk(
        instance: VMInstance,
        apkFile: File,
        versionName: String,
        versionCode: Long,
        hasVoskBundle: Boolean,
        allowSlimDowngrade: Boolean,
    ): Result<EnqueueResult> = withContext(ioDispatcher) {
        if (!vmManager.isRootless(instance.id)) {
            return@withContext Result.failure(IOException("仅支持向 rootless 容器同步 AgentOS.apk"))
        }
        runCatching {
            val instanceDir = File(instance.storagePath)
            val result = queueStore.enqueue(
                instanceDir = instanceDir,
                sourceApk = apkFile,
                appName = "AgentOS",
                packageName = AgentOsSyncPlanner.AGENT_OS_PACKAGE,
                versionName = versionName,
                versionCode = versionCode,
                allowDowngrade = false,
                isAgentOs = true,
                hasVoskBundle = hasVoskBundle,
                allowSlimDowngrade = allowSlimDowngrade,
            )
            refreshQueue(instance.id, instanceDir)
            result
        }
    }

    /**
     * Best-effort offline inspection of an existing AgentOS installation inside <instanceDir>/rootless/data/app.
     * Used to guard stopped instances against accidentally queuing a slim APK over an existing Vosk bundle.
     */
    fun inspectOfflineGuestAgentOs(instanceDir: File): GuestAgentOsInfo {
        val dataAppDir = File(instanceDir, "rootless/data/app")
        if (!dataAppDir.isDirectory) return GuestAgentOsInfo(installed = false)
        val pkgDir = findPackageDir(dataAppDir, AgentOsSyncPlanner.AGENT_OS_PACKAGE)
            ?: return GuestAgentOsInfo(installed = false)
        val baseApk = File(pkgDir, "base.apk")
        val apkSize = if (baseApk.isFile) baseApk.length() else null
        val hasVoskLib = File(pkgDir, "lib/arm64/libvosk.so").isFile ||
            File(pkgDir, "lib/arm64-v8a/libvosk.so").isFile
        val hasVosk = hasVoskLib || (apkSize != null && apkSize >= AgentOsSyncPlanner.VOSK_SIZE_THRESHOLD_BYTES)
        return GuestAgentOsInfo(
            installed = true,
            apkPath = baseApk.takeIf { it.isFile }?.path,
            apkSizeBytes = apkSize,
            hasVoskBundle = hasVosk,
        )
    }

    suspend fun removeEntry(instance: VMInstance, entryId: String) = withContext(ioDispatcher) {
        val instanceDir = File(instance.storagePath)
        queueStore.removeEntry(instanceDir, entryId)
        refreshQueue(instance.id, instanceDir)
    }

    suspend fun clearFinished(instance: VMInstance) = withContext(ioDispatcher) {
        val instanceDir = File(instance.storagePath)
        queueStore.clearFinished(instanceDir)
        refreshQueue(instance.id, instanceDir)
    }

    suspend fun retryFailedEntry(instance: VMInstance, entryId: String): Result<String> = withContext(ioDispatcher) {
        val instanceDir = File(instance.storagePath)
        val entry = queueStore.listEntries(instanceDir).firstOrNull { it.id == entryId }
            ?: return@withContext Result.failure(IOException("未找到该待装记录"))
        val apkFile = queueStore.apkFileFor(instanceDir, entry)
        if (!apkFile.isFile) {
            return@withContext Result.failure(IOException("缓存的 APK 文件已丢失，请重新选择 APK"))
        }
        val isRunning = vmManager.statusFlow(instance.id).value == VMStatus.RUNNING
        if (!isRunning) {
            queueStore.updateStatus(instanceDir, entryId, PendingApkStatus.PENDING, errorMessage = null)
            refreshQueue(instance.id, instanceDir)
            return@withContext Result.success("已重新加入待装队列，下次启动时将自动安装")
        }
        val lock = drainLocks.computeIfAbsent(instance.id) { Mutex() }
        lock.withLock {
            queueStore.updateStatus(instanceDir, entryId, PendingApkStatus.INSTALLING, errorMessage = null)
            refreshQueue(instance.id, instanceDir)
            val outcome = executeSingleQueuedEntry(instance.id, instanceDir, entry)
            refreshQueue(instance.id, instanceDir)
            outcome
        }
    }

    suspend fun drainPendingQueueForBootedInstance(
        instanceId: String,
        instanceDir: File = provisioner.instanceDir(instanceId),
    ): AutoInstallResultEvent? = withContext(ioDispatcher) {
        if (!vmManager.isRootless(instanceId)) return@withContext null
        val lock = drainLocks.computeIfAbsent(instanceId) { Mutex() }
        lock.withLock {
            queueStore.resetStuckInstallingToPending(instanceDir)
            val pending = queueStore.listEntries(instanceDir)
                .filter { it.status == PendingApkStatus.PENDING }
            if (pending.isEmpty()) {
                refreshQueue(instanceId, instanceDir)
                return@withLock null
            }

            refreshQueue(instanceId, instanceDir)
            val pmReady = vmManager.waitForPackageManagerReady(instanceId)
            if (!pmReady) {
                return@withLock null
            }

            var installedCount = 0
            var failedCount = 0
            for (entry in pending) {
                if (!vmManager.isActive(instanceId)) {
                    break
                }
                queueStore.updateStatus(instanceDir, entry.id, PendingApkStatus.INSTALLING, errorMessage = null)
                refreshQueue(instanceId, instanceDir)

                val result = executeSingleQueuedEntry(instanceId, instanceDir, entry)
                if (result.isSuccess) {
                    installedCount++
                } else {
                    failedCount++
                }
                refreshQueue(instanceId, instanceDir)
            }

            if (installedCount == 0 && failedCount == 0) {
                return@withLock null
            }
            val msg = when {
                failedCount == 0 -> "已自动静默安装 $installedCount 个待装 APK"
                installedCount == 0 -> "$failedCount 个待装 APK 自动安装失败，可在队列中查看原因"
                else -> "已自动安装 $installedCount 个 APK，$failedCount 个失败"
            }
            val event = AutoInstallResultEvent(
                instanceId = instanceId,
                installedCount = installedCount,
                failedCount = failedCount,
                summaryMessage = msg,
            )
            _autoInstallEvents.tryEmit(event)
            event
        }
    }

    private suspend fun executeSingleQueuedEntry(
        instanceId: String,
        instanceDir: File,
        entry: PendingApkEntry,
    ): Result<String> {
        val apkFile = queueStore.apkFileFor(instanceDir, entry)
        if (!apkFile.isFile) {
            val msg = "待装 APK 文件丢失，请重新添加"
            queueStore.updateStatus(instanceDir, entry.id, PendingApkStatus.FAILED, errorMessage = msg)
            return Result.failure(IOException(msg))
        }

        if (entry.isAgentOs && !entry.allowSlimDowngrade) {
            val installedInfo = vmManager.inspectGuestAgentOs(instanceId)
            val candidateInfo = CandidateAgentOsInfo(
                versionCode = entry.versionCode.toInt().takeIf { it > 0 },
                versionName = entry.versionName,
                apkSizeBytes = entry.sizeBytes,
                hasVoskBundle = entry.hasVoskBundle
                    ?: (entry.sizeBytes >= AgentOsSyncPlanner.VOSK_SIZE_THRESHOLD_BYTES),
            )
            when (val decision = AgentOsSyncPlanner.decide(installedInfo, candidateInfo, allowSlimDowngrade = false)) {
                is AgentOsSyncDecision.BlockedWouldLoseVosk -> {
                    val msg = "已拦截 AgentOS 覆盖：容器内当前版本含离线 Vosk 中文语音包，待装包不含离线模型。"
                    queueStore.updateStatus(instanceDir, entry.id, PendingApkStatus.FAILED, errorMessage = msg)
                    return Result.failure(IOException(msg))
                }
                is AgentOsSyncDecision.AlreadyUpToDate -> {
                    queueStore.updateStatus(
                        instanceDir,
                        entry.id,
                        PendingApkStatus.INSTALLED,
                        errorMessage = null,
                        deleteApkFile = true,
                    )
                    return Result.success("容器内 AgentOS 已是最新（versionCode ${decision.installedVersionCode}）")
                }
                is AgentOsSyncDecision.ProceedInstall -> Unit
            }
        }

        val installRes = vmManager.installGuestApk(
            instanceId = instanceId,
            apkFile = apkFile,
            allowDowngrade = entry.allowDowngrade,
            launchAgentOsAfterInstall = entry.isAgentOs,
        )
        return installRes.fold(
            onSuccess = { msg ->
                queueStore.updateStatus(
                    instanceDir,
                    entry.id,
                    PendingApkStatus.INSTALLED,
                    errorMessage = null,
                    deleteApkFile = true,
                )
                Result.success(msg)
            },
            onFailure = { err ->
                val msg = err.message ?: "安装失败"
                queueStore.updateStatus(
                    instanceDir,
                    entry.id,
                    PendingApkStatus.FAILED,
                    errorMessage = msg,
                    deleteApkFile = false,
                )
                Result.failure(err)
            },
        )
    }

    private fun findPackageDir(dataAppDir: File, packageName: String): File? {
        val children = dataAppDir.listFiles() ?: return null
        for (child in children) {
            if (!child.isDirectory) continue
            if (child.name.startsWith("$packageName-")) return child
            if (child.name.startsWith("~~")) {
                val nested = child.listFiles() ?: continue
                for (sub in nested) {
                    if (sub.isDirectory && sub.name.startsWith("$packageName-")) {
                        return sub
                    }
                }
            }
        }
        return null
    }

    companion object {
        internal fun createForTesting(
            vmManager: VineVMManager,
            provisioner: InstanceProvisioner,
            queueStore: PendingApkQueueStore,
            ioDispatcher: CoroutineDispatcher,
        ): InstanceApkInstallManager = InstanceApkInstallManager(
            vmManager = vmManager,
            provisioner = provisioner,
            queueStore = queueStore,
            ioDispatcher = ioDispatcher,
        )
    }
}
