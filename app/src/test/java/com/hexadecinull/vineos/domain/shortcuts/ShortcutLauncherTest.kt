package com.hexadecinull.vineos.domain.shortcuts

import com.google.common.truth.Truth.assertThat
import com.hexadecinull.vineos.data.models.VMInstance
import com.hexadecinull.vineos.data.models.VMStatus
import com.hexadecinull.vineos.data.repository.InstanceRepository
import com.hexadecinull.vineos.domain.VineVMManager
import com.hexadecinull.vineos.ui.navigation.Screen
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Test

class ShortcutLauncherTest {
    private val instanceRepo = mockk<InstanceRepository>(relaxed = true)
    private val vmManager = mockk<VineVMManager>(relaxed = true)
    private val store = mockk<AppShortcutStore>(relaxed = true)
    private val launcher = ShortcutLauncher(instanceRepo, vmManager, store)

    @Test
    fun `shortcut resumes paused instance and opens its display`() = runTest {
        val instance = VMInstance(
            id = "paused-instance",
            name = "Paused",
            romId = "rom",
            romVersion = "1",
            storagePath = "/instances/paused-instance",
            status = VMStatus.PAUSED,
            androidVersionDisplay = "Android",
        )
        val target = ShortcutTarget(instance.id, "com.example.app")
        coEvery { instanceRepo.getById(instance.id) } returns instance
        every { vmManager.statusFlow(instance.id) } returns MutableStateFlow(VMStatus.PAUSED)
        val route = launcher.prepare(target)

        assertThat(route).isEqualTo(Screen.VMDisplay.createRoute(instance.id))
        verify { vmManager.resumeInstance(instance.id) }
        verify { vmManager.launchAppWhenReady(instance.id, target.packageName) }
        coVerify { instanceRepo.touchLastUsed(instance.id) }
        verify(exactly = 0) { vmManager.startInstance(any()) }
    }

    @Test
    fun `shortcut starts when paused database status is stale`() = runTest {
        val instance = VMInstance(
            id = "stale-paused-instance",
            name = "Stale paused",
            romId = "rom",
            romVersion = "1",
            storagePath = "/instances/stale-paused-instance",
            status = VMStatus.PAUSED,
            androidVersionDisplay = "Android",
        )
        val target = ShortcutTarget(instance.id, "com.example.app")
        coEvery { instanceRepo.getById(instance.id) } returns instance
        every { vmManager.statusFlow(instance.id) } returns MutableStateFlow(VMStatus.STOPPED)
        every { vmManager.isActive(instance.id) } returns false

        val route = launcher.prepare(target)

        assertThat(route).isEqualTo(Screen.VMDisplay.createRoute(instance.id))
        verify { vmManager.startInstance(instance) }
        verify(exactly = 0) { vmManager.resumeInstance(instance.id) }
    }
}
