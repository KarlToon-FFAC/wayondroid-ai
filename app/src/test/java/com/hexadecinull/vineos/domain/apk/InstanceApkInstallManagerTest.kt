package com.hexadecinull.vineos.domain.apk

import com.google.common.truth.Truth.assertThat
import com.hexadecinull.vineos.data.models.VMInstance
import com.hexadecinull.vineos.data.models.VMStatus
import com.hexadecinull.vineos.domain.InstanceProvisioner
import com.hexadecinull.vineos.domain.VineVMManager
import com.hexadecinull.vineos.update.AgentOsSyncPlanner
import com.hexadecinull.vineos.update.GuestAgentOsInfo
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class InstanceApkInstallManagerTest {
    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    private val testDispatcher = UnconfinedTestDispatcher()
    private lateinit var vmManager: VineVMManager
    private lateinit var provisioner: InstanceProvisioner
    private lateinit var queueStore: PendingApkQueueStore
    private lateinit var manager: InstanceApkInstallManager

    @Before
    fun setUp() {
        vmManager = mockk(relaxed = true)
        provisioner = mockk(relaxed = true)
        queueStore = PendingApkQueueStore()
        manager = InstanceApkInstallManager.createForTesting(
            vmManager = vmManager,
            provisioner = provisioner,
            queueStore = queueStore,
            ioDispatcher = testDispatcher,
        )
    }

    @Test
    fun `installOrEnqueue queues offline when instance is STOPPED`() = runTest(testDispatcher) {
        val instanceDir = tempFolder.newFolder("inst-offline")
        val apkFile = tempFolder.newFile("app.apk").apply { writeText("offline-apk") }
        val instance = buildInstance("inst-1", instanceDir, VMStatus.STOPPED)

        every { vmManager.isRootless("inst-1") } returns true
        every { vmManager.statusFlow("inst-1") } returns MutableStateFlow(VMStatus.STOPPED)

        val res = manager.installOrEnqueue(instance, buildParsedApk(apkFile, "MyApp", "com.example.myapp"))

        assertThat(res.success).isTrue()
        assertThat(res.mode).isEqualTo(ApkInstallExecutionMode.OFFLINE_QUEUED)
        assertThat(res.message).contains("下次启动时将自动静默安装")
        assertThat(manager.queues.value["inst-1"]?.pendingCount).isEqualTo(1)
        coVerify(exactly = 0) { vmManager.installGuestApk(any(), any(), any(), any()) }
    }

    @Test
    fun `installOrEnqueue installs immediately when instance is RUNNING`() = runTest(testDispatcher) {
        val instanceDir = tempFolder.newFolder("inst-online")
        val apkFile = tempFolder.newFile("live.apk").apply { writeText("online-apk") }
        val instance = buildInstance("inst-2", instanceDir, VMStatus.RUNNING)

        every { vmManager.isRootless("inst-2") } returns true
        every { vmManager.statusFlow("inst-2") } returns MutableStateFlow(VMStatus.RUNNING)
        coEvery { vmManager.installGuestApk("inst-2", apkFile, false, false) } returns Result.success("安装成功")

        val res = manager.installOrEnqueue(instance, buildParsedApk(apkFile, "LiveApp", "com.example.live"))

        assertThat(res.success).isTrue()
        assertThat(res.mode).isEqualTo(ApkInstallExecutionMode.ONLINE_IMMEDIATE)
        assertThat(res.message).contains("已直接安装")
        coVerify(exactly = 1) { vmManager.installGuestApk("inst-2", apkFile, false, false) }
    }

    @Test
    fun `drainPendingQueueForBootedInstance installs sequentially and continues past failures`() = runTest(testDispatcher) {
        val instanceDir = tempFolder.newFolder("inst-drain")
        val apk1 = tempFolder.newFile("ok1.apk").apply { writeText("ok1") }
        val apk2 = tempFolder.newFile("bad.apk").apply { writeText("bad") }
        val apk3 = tempFolder.newFile("ok2.apk").apply { writeText("ok2") }

        val e1 = queueStore.enqueue(instanceDir, apk1, "App1", "com.ex.one", "1.0", 1L).entry
        val e2 = queueStore.enqueue(instanceDir, apk2, "App2", "com.ex.two", "1.0", 1L).entry
        val e3 = queueStore.enqueue(instanceDir, apk3, "App3", "com.ex.three", "1.0", 1L).entry

        every { vmManager.isRootless("inst-drain") } returns true
        every { vmManager.isActive("inst-drain") } returns true
        coEvery { vmManager.waitForPackageManagerReady("inst-drain", any(), any()) } returns true
        coEvery { vmManager.installGuestApk("inst-drain", match { it.name == e1.apkFileName }, false, false) } returns Result.success("安装成功")
        coEvery { vmManager.installGuestApk("inst-drain", match { it.name == e2.apkFileName }, false, false) } returns Result.failure(IOException("签名冲突"))
        coEvery { vmManager.installGuestApk("inst-drain", match { it.name == e3.apkFileName }, false, false) } returns Result.success("安装成功")

        val event = manager.drainPendingQueueForBootedInstance("inst-drain", instanceDir)

        assertThat(event).isNotNull()
        assertThat(event!!.installedCount).isEqualTo(2)
        assertThat(event.failedCount).isEqualTo(1)

        val entries = queueStore.listEntries(instanceDir).associateBy { it.id }
        assertThat(entries[e1.id]?.status).isEqualTo(PendingApkStatus.INSTALLED)
        assertThat(queueStore.apkFileFor(instanceDir, e1).exists()).isFalse()

        assertThat(entries[e2.id]?.status).isEqualTo(PendingApkStatus.FAILED)
        assertThat(entries[e2.id]?.errorMessage).contains("签名冲突")
        assertThat(queueStore.apkFileFor(instanceDir, e2).isFile).isTrue()

        assertThat(entries[e3.id]?.status).isEqualTo(PendingApkStatus.INSTALLED)
        assertThat(queueStore.apkFileFor(instanceDir, e3).exists()).isFalse()
    }

    @Test
    fun `drainPendingQueueForBootedInstance enforces Vosk protection for queued AgentOS apk`() = runTest(testDispatcher) {
        val instanceDir = tempFolder.newFolder("inst-agentos-vosk")
        val slimApk = tempFolder.newFile("slim-agentos.apk").apply { writeText("slim") }
        val instance = buildInstance("inst-vosk", instanceDir, VMStatus.STOPPED)

        every { vmManager.isRootless("inst-vosk") } returns true
        every { vmManager.isActive("inst-vosk") } returns true
        coEvery { vmManager.waitForPackageManagerReady("inst-vosk", any(), any()) } returns true
        coEvery { vmManager.inspectGuestAgentOs("inst-vosk") } returns GuestAgentOsInfo(
            installed = true,
            versionCode = 10,
            apkSizeBytes = 55L * 1024L * 1024L,
            hasVoskBundle = true,
        )

        val enqueued = manager.enqueueAgentOsApk(
            instance = instance,
            apkFile = slimApk,
            versionName = "0.2.0",
            versionCode = 20L,
            hasVoskBundle = false,
            allowSlimDowngrade = false,
        )
        assertThat(enqueued.isSuccess).isTrue()

        val event = manager.drainPendingQueueForBootedInstance("inst-vosk", instanceDir)
        assertThat(event).isNotNull()
        assertThat(event!!.installedCount).isEqualTo(0)
        assertThat(event.failedCount).isEqualTo(1)

        val entry = queueStore.listEntries(instanceDir).single()
        assertThat(entry.status).isEqualTo(PendingApkStatus.FAILED)
        assertThat(entry.errorMessage).contains("Vosk")
        coVerify(exactly = 0) { vmManager.installGuestApk(any(), any(), any(), any()) }
    }

    @Test
    fun `inspectOfflineGuestAgentOs detects Vosk library in rootless data app dir`() {
        val instanceDir = tempFolder.newFolder("inst-offline-vosk")
        val libDir = File(instanceDir, "rootless/data/app/~~hash123/${AgentOsSyncPlanner.AGENT_OS_PACKAGE}-xyz/lib/arm64")
        libDir.mkdirs()
        File(libDir, "libvosk.so").writeText("so")
        File(libDir.parentFile!!.parentFile!!, "base.apk").writeText("apk")

        val info = manager.inspectOfflineGuestAgentOs(instanceDir)
        assertThat(info.installed).isTrue()
        assertThat(info.hasVoskBundle).isTrue()
    }

    private fun buildInstance(id: String, dir: File, status: VMStatus) = VMInstance(
        id = id,
        name = "Test $id",
        romId = "rom-1",
        romVersion = "13",
        storagePath = dir.absolutePath,
        status = status,
        androidVersionDisplay = "Android 13",
    )

    private fun buildParsedApk(file: File, appName: String, pkg: String) = ParsedApkMetadata(
        displayFileName = file.name,
        tempFile = file,
        appName = appName,
        packageName = pkg,
        versionName = "1.0.0",
        versionCode = 1L,
        sizeBytes = file.length(),
        sha256 = PendingApkQueueStore.sha256OfFile(file),
    )
}
