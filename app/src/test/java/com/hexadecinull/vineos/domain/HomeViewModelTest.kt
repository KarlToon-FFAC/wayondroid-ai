package com.hexadecinull.vineos.domain

import com.google.common.truth.Truth.assertThat
import com.hexadecinull.vineos.data.models.VMInstance
import com.hexadecinull.vineos.data.models.VMStatus
import com.hexadecinull.vineos.data.repository.InstanceRepository
import com.hexadecinull.vineos.domain.apk.AutoInstallResultEvent
import com.hexadecinull.vineos.domain.apk.InstanceApkInstallManager
import com.hexadecinull.vineos.domain.apk.InstanceApkQueueSummary
import com.hexadecinull.vineos.domain.apk.LocalApkInspector
import com.hexadecinull.vineos.ui.viewmodel.HomeViewModel
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModelTest {
    private val testDispatcher = UnconfinedTestDispatcher()

    private lateinit var instanceRepo: InstanceRepository
    private lateinit var vmManager: VineVMManager
    private lateinit var apkInstallManager: InstanceApkInstallManager
    private lateinit var localApkInspector: LocalApkInspector
    private lateinit var queuesFlow: MutableStateFlow<Map<String, InstanceApkQueueSummary>>
    private lateinit var autoInstallEvents: MutableSharedFlow<AutoInstallResultEvent>
    private lateinit var viewModel: HomeViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        instanceRepo = mockk(relaxed = true)
        vmManager = mockk(relaxed = true)
        apkInstallManager = mockk(relaxed = true)
        localApkInspector = mockk(relaxed = true)
        queuesFlow = MutableStateFlow(emptyMap())
        autoInstallEvents = MutableSharedFlow(extraBufferCapacity = 4)
        every { instanceRepo.observeAll() } returns flowOf(emptyList())
        every { vmManager.hostSupports32bit } returns true
        every { apkInstallManager.queues } returns queuesFlow
        every { apkInstallManager.autoInstallEvents } returns autoInstallEvents
        viewModel = HomeViewModel(instanceRepo, vmManager, apkInstallManager, localApkInspector)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `initial uiState has empty instances and isLoading false`() = runTest(testDispatcher) {
        val state = viewModel.uiState.first { !it.isLoading }
        assertThat(state.instances).isEmpty()
        assertThat(state.isLoading).isFalse()
        assertThat(state.error).isNull()
    }

    @Test
    fun `uiState reflects instances from repository`() = runTest(testDispatcher) {
        val instances = listOf(buildInstance("1"), buildInstance("2"))
        every { instanceRepo.observeAll() } returns flowOf(instances)
        val vm = HomeViewModel(instanceRepo, vmManager, apkInstallManager, localApkInspector)
        val state = vm.uiState.first { it.instances.isNotEmpty() }
        assertThat(state.instances).hasSize(2)
    }

    @Test
    fun `launchInstance updates status to BOOTING and calls vmManager`() = runTest(testDispatcher) {
        val instance = buildInstance("test-id")
        viewModel.launchInstance(instance)
        coVerify { instanceRepo.updateStatus("test-id", VMStatus.BOOTING) }
        coVerify { instanceRepo.touchLastUsed("test-id") }
        coVerify { vmManager.startInstance(instance) }
    }

    @Test
    fun `stopInstance calls vmManager and updates status to STOPPED`() = runTest(testDispatcher) {
        val instance = buildInstance("stop-id")
        viewModel.stopInstance(instance)
        coVerify { vmManager.stopInstance(instance) }
        coVerify { instanceRepo.updateStatus("stop-id", VMStatus.STOPPED) }
    }

    @Test
    fun `pauseInstance delegates to vmManager`() {
        viewModel.pauseInstance(buildInstance("pause-id", status = VMStatus.RUNNING))
        verify { vmManager.pauseInstance("pause-id") }
    }

    @Test
    fun `resumeInstance delegates to vmManager`() {
        viewModel.resumeInstance(buildInstance("resume-id", status = VMStatus.PAUSED))
        verify { vmManager.resumeInstance("resume-id") }
    }

    @Test
    fun `deleteInstance calls repo delete`() = runTest(testDispatcher) {
        val instance = buildInstance("del-id", status = VMStatus.STOPPED)
        viewModel.deleteInstance(instance)
        coVerify { instanceRepo.delete(instance) }
    }

    @Test
    fun `deleteInstance stops running instance before deleting`() = runTest(testDispatcher) {
        val instance = buildInstance("del-run-id", status = VMStatus.RUNNING)
        viewModel.deleteInstance(instance)
        coVerify { vmManager.killInstance("del-run-id") }
        coVerify { instanceRepo.delete(instance) }
    }

    @Test
    fun `hostSupports32bit delegates to vmManager`() {
        every { vmManager.hostSupports32bit } returns false
        val vm = HomeViewModel(instanceRepo, vmManager, apkInstallManager, localApkInspector)
        assertThat(vm.hostSupports32bit).isFalse()
    }

    @Test
    fun `clearError resets error state`() = runTest(testDispatcher) {
        viewModel.clearError()
        val state = viewModel.uiState.first { !it.isLoading }
        assertThat(state.error).isNull()
    }

    @Test
    fun `openApkDialog and dismissApkDialog manage dialog state`() = runTest(testDispatcher) {
        val instance = buildInstance("inst-1")
        viewModel.openApkDialog(instance)
        assertThat(viewModel.apkDialogState.value?.instanceId).isEqualTo("inst-1")
        viewModel.dismissApkDialog()
        assertThat(viewModel.apkDialogState.value).isNull()
    }

    private fun buildInstance(id: String, status: VMStatus = VMStatus.STOPPED) = VMInstance(
        id = id,
        name = "Instance $id",
        romId = "vine-rom-7",
        romVersion = "7.1.2",
        storagePath = "/data/instances/$id",
        status = status,
        androidVersionDisplay = "Android 7.1 Nougat",
    )
}
