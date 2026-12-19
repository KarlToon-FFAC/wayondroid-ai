package com.hexadecinull.vineos.domain.apk

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Persistent per-instance offline APK queue stored at <instanceDir>/pending-apks/.
 *
 * Kept outside <instanceDir>/rootless/data so that first-boot rootfs extraction
 * (which clears rootless/data when rootfs.stamp is missing) cannot wipe queued APKs,
 * while deleting the instance automatically cleans up the queue.
 */
@Singleton
class PendingApkQueueStore @Inject constructor() {
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    private val dirLocks = ConcurrentHashMap<String, Any>()

    private fun lockFor(instanceDir: File): Any =
        dirLocks.computeIfAbsent(instanceDir.absolutePath) { Any() }

    fun queueDir(instanceDir: File): File = File(instanceDir, QUEUE_DIR_NAME)

    fun queueFile(instanceDir: File): File = File(queueDir(instanceDir), QUEUE_FILE_NAME)

    fun apkFileFor(instanceDir: File, entry: PendingApkEntry): File =
        File(queueDir(instanceDir), entry.apkFileName)

    fun listEntries(instanceDir: File): List<PendingApkEntry> = synchronized(lockFor(instanceDir)) {
        readEntriesLocked(instanceDir)
    }

    fun getSummary(instanceDir: File): InstanceApkQueueSummary =
        InstanceApkQueueSummary(listEntries(instanceDir))

    fun enqueue(
        instanceDir: File,
        sourceApk: File,
        appName: String,
        packageName: String,
        versionName: String,
        versionCode: Long,
        sha256: String? = null,
        allowDowngrade: Boolean = false,
        isAgentOs: Boolean = false,
        hasVoskBundle: Boolean? = null,
        allowSlimDowngrade: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): EnqueueResult = synchronized(lockFor(instanceDir)) {
        if (!sourceApk.isFile) {
            throw IOException("源 APK 文件不存在：${sourceApk.name}")
        }
        val dir = queueDir(instanceDir)
        if (!dir.exists() && !dir.mkdirs()) {
            throw IOException("无法创建实例待装 APK 目录：${dir.absolutePath}")
        }

        val entries = readEntriesLocked(instanceDir).toMutableList()
        val id = UUID.randomUUID().toString()
        val apkFileName = "$id.apk"
        val destFile = File(dir, apkFileName)
        sourceApk.copyTo(destFile, overwrite = true)
        destFile.setReadable(true, false)

        val computedSha = sha256?.lowercase()?.takeIf { it.length == 64 } ?: sha256OfFile(destFile)
        val sizeBytes = destFile.length()

        var replacedExisting = false
        val iterator = entries.iterator()
        while (iterator.hasNext()) {
            val existing = iterator.next()
            if (existing.packageName == packageName && existing.status == PendingApkStatus.PENDING) {
                File(dir, existing.apkFileName).delete()
                iterator.remove()
                replacedExisting = true
            }
        }

        val newEntry = PendingApkEntry(
            id = id,
            appName = appName.ifBlank { packageName },
            packageName = packageName,
            versionName = versionName.ifBlank { "-" },
            versionCode = versionCode,
            sizeBytes = sizeBytes,
            sha256 = computedSha,
            apkFileName = apkFileName,
            addedAtMs = nowMs,
            status = PendingApkStatus.PENDING,
            errorMessage = null,
            allowDowngrade = allowDowngrade,
            isAgentOs = isAgentOs,
            hasVoskBundle = hasVoskBundle,
            allowSlimDowngrade = allowSlimDowngrade,
        )
        entries.add(newEntry)
        writeEntriesLocked(instanceDir, entries)
        EnqueueResult(entry = newEntry, replacedExisting = replacedExisting)
    }

    fun updateStatus(
        instanceDir: File,
        entryId: String,
        status: PendingApkStatus,
        errorMessage: String? = null,
        deleteApkFile: Boolean = false,
    ): PendingApkEntry? = synchronized(lockFor(instanceDir)) {
        val entries = readEntriesLocked(instanceDir).toMutableList()
        val idx = entries.indexOfFirst { it.id == entryId }
        if (idx < 0) return null
        val current = entries[idx]
        if (deleteApkFile) {
            apkFileFor(instanceDir, current).delete()
        }
        val updated = current.copy(
            status = status,
            errorMessage = errorMessage,
        )
        entries[idx] = updated
        writeEntriesLocked(instanceDir, entries)
        updated
    }

    fun removeEntry(instanceDir: File, entryId: String): Boolean = synchronized(lockFor(instanceDir)) {
        val entries = readEntriesLocked(instanceDir).toMutableList()
        val idx = entries.indexOfFirst { it.id == entryId }
        if (idx < 0) return false
        val removed = entries.removeAt(idx)
        apkFileFor(instanceDir, removed).delete()
        writeEntriesLocked(instanceDir, entries)
        true
    }

    fun clearFinished(instanceDir: File): Int = synchronized(lockFor(instanceDir)) {
        val entries = readEntriesLocked(instanceDir).toMutableList()
        var removedCount = 0
        val iterator = entries.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next()
            if (item.status == PendingApkStatus.INSTALLED || item.status == PendingApkStatus.FAILED) {
                apkFileFor(instanceDir, item).delete()
                iterator.remove()
                removedCount++
            }
        }
        if (removedCount > 0) {
            writeEntriesLocked(instanceDir, entries)
        }
        removedCount
    }

    fun resetStuckInstallingToPending(instanceDir: File): Int = synchronized(lockFor(instanceDir)) {
        val entries = readEntriesLocked(instanceDir).toMutableList()
        var changed = 0
        for (i in entries.indices) {
            val item = entries[i]
            if (item.status == PendingApkStatus.INSTALLING) {
                val apkExists = apkFileFor(instanceDir, item).isFile
                entries[i] = if (apkExists) {
                    item.copy(status = PendingApkStatus.PENDING, errorMessage = null)
                } else {
                    item.copy(
                        status = PendingApkStatus.FAILED,
                        errorMessage = "上次安装意外中断且缓存 APK 已丢失，请重新选择 APK",
                    )
                }
                changed++
            }
        }
        if (changed > 0) {
            writeEntriesLocked(instanceDir, entries)
        }
        changed
    }

    private fun readEntriesLocked(instanceDir: File): List<PendingApkEntry> {
        val file = queueFile(instanceDir)
        if (!file.isFile) return emptyList()
        return runCatching {
            val text = file.readText()
            if (text.isBlank()) emptyList() else json.decodeFromString<List<PendingApkEntry>>(text)
        }.getOrDefault(emptyList())
    }

    private fun writeEntriesLocked(instanceDir: File, entries: List<PendingApkEntry>) {
        val dir = queueDir(instanceDir)
        if (!dir.exists()) dir.mkdirs()
        val file = queueFile(instanceDir)
        val tmp = File(dir, "$QUEUE_FILE_NAME.tmp")
        tmp.writeText(json.encodeToString(entries))
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
    }

    companion object {
        const val QUEUE_DIR_NAME = "pending-apks"
        const val QUEUE_FILE_NAME = "queue.json"

        fun sha256OfFile(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    digest.update(buf, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        fun formatPmInstallError(rawOutput: String): String {
            val out = rawOutput.trim()
            return when {
                out.contains("INSTALL_FAILED_UPDATE_INCOMPATIBLE", ignoreCase = true) ||
                    out.contains("signatures do not match", ignoreCase = true) ->
                    "签名冲突（INSTALL_FAILED_UPDATE_INCOMPATIBLE）：容器内已存在同包名但签名不同的应用，请先在容器内卸载旧版后重试。"
                out.contains("INSTALL_FAILED_VERSION_DOWNGRADE", ignoreCase = true) ->
                    "版本降级被拦截（INSTALL_FAILED_VERSION_DOWNGRADE）：容器内已安装更高版本。"
                out.contains("INSTALL_FAILED_NO_MATCHING_ABIS", ignoreCase = true) ->
                    "架构不兼容（INSTALL_FAILED_NO_MATCHING_ABIS）：该 APK 不包含当前容器支持的原生库架构。"
                out.contains("INSTALL_FAILED_INSUFFICIENT_STORAGE", ignoreCase = true) ->
                    "容器存储空间不足（INSTALL_FAILED_INSUFFICIENT_STORAGE）。"
                out.contains("INSTALL_FAILED_OLDER_SDK", ignoreCase = true) ->
                    "系统版本过低（INSTALL_FAILED_OLDER_SDK）：该 APK 需要更高版本的 Android。"
                out.contains("INSTALL_FAILED_INVALID_APK", ignoreCase = true) ||
                    out.contains("INSTALL_PARSE_FAILED", ignoreCase = true) ->
                    "APK 文件解析失败或已损坏（$out）。"
                out.contains("Can't find service: package", ignoreCase = true) ||
                    out.contains("System service", ignoreCase = true) ->
                    "容器 PackageManager 服务尚未就绪，请稍后重试。"
                out.isBlank() -> "容器内 pm install 返回空结果，安装失败。"
                else -> "安装失败：$out"
            }
        }
    }
}
