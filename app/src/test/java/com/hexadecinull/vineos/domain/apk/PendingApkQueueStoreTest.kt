package com.hexadecinull.vineos.domain.apk

import com.google.common.truth.Truth.assertThat
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PendingApkQueueStoreTest {
    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    @Test
    fun `enqueue persists metadata and apk file across store instances`() {
        val instanceDir = tempFolder.newFolder("inst-1")
        val sourceApk = tempFolder.newFile("demo.apk").apply { writeText("fake-apk-bytes-v1") }

        val store1 = PendingApkQueueStore()
        val result = store1.enqueue(
            instanceDir = instanceDir,
            sourceApk = sourceApk,
            appName = "Demo App",
            packageName = "com.example.demo",
            versionName = "1.0.0",
            versionCode = 10L,
            nowMs = 123456L,
        )

        assertThat(result.replacedExisting).isFalse()
        assertThat(result.entry.status).isEqualTo(PendingApkStatus.PENDING)
        assertThat(result.entry.sizeBytes).isEqualTo(sourceApk.length())
        assertThat(result.entry.sha256).hasLength(64)
        assertThat(store1.apkFileFor(instanceDir, result.entry).isFile).isTrue()

        // Re-read using a fresh store instance
        val store2 = PendingApkQueueStore()
        val entries = store2.listEntries(instanceDir)
        assertThat(entries).hasSize(1)
        assertThat(entries[0].packageName).isEqualTo("com.example.demo")
        assertThat(entries[0].appName).isEqualTo("Demo App")
        assertThat(entries[0].versionCode).isEqualTo(10L)
    }

    @Test
    fun `enqueue preserves order for multiple distinct packages`() {
        val instanceDir = tempFolder.newFolder("inst-multi")
        val apkA = tempFolder.newFile("a.apk").apply { writeText("apk-a") }
        val apkB = tempFolder.newFile("b.apk").apply { writeText("apk-b") }
        val store = PendingApkQueueStore()

        store.enqueue(instanceDir, apkA, "App A", "com.example.a", "1.0", 1L, nowMs = 100L)
        store.enqueue(instanceDir, apkB, "App B", "com.example.b", "2.0", 2L, nowMs = 200L)

        val entries = store.listEntries(instanceDir)
        assertThat(entries.map { it.packageName }).containsExactly("com.example.a", "com.example.b").inOrder()
    }

    @Test
    fun `enqueue replaces existing PENDING entry with same packageName and deletes old apk`() {
        val instanceDir = tempFolder.newFolder("inst-dedup")
        val apkV1 = tempFolder.newFile("v1.apk").apply { writeText("version-1-bytes") }
        val apkV2 = tempFolder.newFile("v2.apk").apply { writeText("version-2-longer-bytes") }
        val store = PendingApkQueueStore()

        val r1 = store.enqueue(instanceDir, apkV1, "Demo", "com.example.demo", "1.0", 1L, nowMs = 100L)
        val oldApkFile = store.apkFileFor(instanceDir, r1.entry)
        assertThat(oldApkFile.isFile).isTrue()

        val r2 = store.enqueue(instanceDir, apkV2, "Demo", "com.example.demo", "2.0", 2L, nowMs = 200L)
        assertThat(r2.replacedExisting).isTrue()
        assertThat(oldApkFile.exists()).isFalse()
        assertThat(store.apkFileFor(instanceDir, r2.entry).isFile).isTrue()

        val entries = store.listEntries(instanceDir)
        assertThat(entries).hasSize(1)
        assertThat(entries[0].versionName).isEqualTo("2.0")
        assertThat(entries[0].versionCode).isEqualTo(2L)
    }

    @Test
    fun `status transitions and clearFinished behave accurately`() {
        val instanceDir = tempFolder.newFolder("inst-status")
        val apk1 = tempFolder.newFile("p1.apk").apply { writeText("p1") }
        val apk2 = tempFolder.newFile("p2.apk").apply { writeText("p2") }
        val apk3 = tempFolder.newFile("p3.apk").apply { writeText("p3") }
        val store = PendingApkQueueStore()

        val e1 = store.enqueue(instanceDir, apk1, "App 1", "com.ex.one", "1.0", 1L).entry
        val e2 = store.enqueue(instanceDir, apk2, "App 2", "com.ex.two", "1.0", 1L).entry
        val e3 = store.enqueue(instanceDir, apk3, "App 3", "com.ex.three", "1.0", 1L).entry

        store.updateStatus(instanceDir, e1.id, PendingApkStatus.INSTALLING)
        store.updateStatus(instanceDir, e1.id, PendingApkStatus.INSTALLED, deleteApkFile = true)
        assertThat(store.apkFileFor(instanceDir, e1).exists()).isFalse()

        store.updateStatus(instanceDir, e2.id, PendingApkStatus.FAILED, errorMessage = "签名冲突", deleteApkFile = false)
        assertThat(store.apkFileFor(instanceDir, e2).isFile).isTrue()

        val summary = store.getSummary(instanceDir)
        assertThat(summary.installedCount).isEqualTo(1)
        assertThat(summary.failedCount).isEqualTo(1)
        assertThat(summary.pendingCount).isEqualTo(1)

        val cleared = store.clearFinished(instanceDir)
        assertThat(cleared).isEqualTo(2)
        assertThat(store.apkFileFor(instanceDir, e2).exists()).isFalse()
        assertThat(store.listEntries(instanceDir).map { it.id }).containsExactly(e3.id)
    }

    @Test
    fun `removeEntry deletes entry and staged apk`() {
        val instanceDir = tempFolder.newFolder("inst-remove")
        val apk = tempFolder.newFile("rem.apk").apply { writeText("rem") }
        val store = PendingApkQueueStore()

        val entry = store.enqueue(instanceDir, apk, "Rem", "com.ex.rem", "1.0", 1L).entry
        val staged = store.apkFileFor(instanceDir, entry)
        assertThat(staged.isFile).isTrue()

        assertThat(store.removeEntry(instanceDir, entry.id)).isTrue()
        assertThat(staged.exists()).isFalse()
        assertThat(store.listEntries(instanceDir)).isEmpty()
    }

    @Test
    fun `resetStuckInstallingToPending recovers intact apk and fails missing apk`() {
        val instanceDir = tempFolder.newFolder("inst-recover")
        val apk1 = tempFolder.newFile("ok.apk").apply { writeText("ok") }
        val apk2 = tempFolder.newFile("gone.apk").apply { writeText("gone") }
        val store = PendingApkQueueStore()

        val e1 = store.enqueue(instanceDir, apk1, "Ok", "com.ex.ok", "1.0", 1L).entry
        val e2 = store.enqueue(instanceDir, apk2, "Gone", "com.ex.gone", "1.0", 1L).entry
        store.updateStatus(instanceDir, e1.id, PendingApkStatus.INSTALLING)
        store.updateStatus(instanceDir, e2.id, PendingApkStatus.INSTALLING)
        store.apkFileFor(instanceDir, e2).delete()

        val changed = store.resetStuckInstallingToPending(instanceDir)
        assertThat(changed).isEqualTo(2)
        val after = store.listEntries(instanceDir).associateBy { it.id }
        assertThat(after[e1.id]?.status).isEqualTo(PendingApkStatus.PENDING)
        assertThat(after[e2.id]?.status).isEqualTo(PendingApkStatus.FAILED)
    }

    @Test
    fun `formatPmInstallError translates common Android pm failures into Chinese`() {
        assertThat(PendingApkQueueStore.formatPmInstallError("Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE]"))
            .contains("签名冲突")
        assertThat(PendingApkQueueStore.formatPmInstallError("Failure [INSTALL_FAILED_NO_MATCHING_ABIS]"))
            .contains("架构不兼容")
        assertThat(PendingApkQueueStore.formatPmInstallError("Failure [INSTALL_FAILED_VERSION_DOWNGRADE]"))
            .contains("版本降级")
        assertThat(PendingApkQueueStore.formatPmInstallError("Failure [INSTALL_FAILED_INSUFFICIENT_STORAGE]"))
            .contains("存储空间不足")
        assertThat(PendingApkQueueStore.formatPmInstallError("")).contains("空结果")
    }
}
