package com.hexadecinull.vineos.voice

import android.content.Context
import android.util.Log
import com.hexadecinull.vineos.data.models.AgentOsConfigSnapshot
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets

/**
 * Atomically mirrors unified AgentOS configuration between the host app and embedded guest
 * instances via {@code rootless/data/data/ai.agentos.console/files/agentos-config.json}.
 */
object AgentOsConfigSync {
    private const val TAG = "AgentOsConfigSync"
    const val CONFIG_FILE_NAME = "agentos-config.json"
    private const val AGENTOS_FILES_REL = "rootless/data/data/ai.agentos.console/files"
    private val UUID_DIR = Regex("[0-9a-f-]{36}")

    fun syncFromContext(context: Context, snapshot: AgentOsConfigSnapshot): Int {
        val instancesDir = File(context.applicationContext.filesDir, "instances")
        return syncToInstancesRoot(instancesDir, snapshot)
    }

    fun readNewestFromContext(context: Context): AgentOsConfigSnapshot? {
        val instancesDir = File(context.applicationContext.filesDir, "instances")
        return readNewestFromInstancesRoot(instancesDir)
    }

    fun syncToInstancesRoot(instancesDir: File, snapshot: AgentOsConfigSnapshot): Int {
        val dirs = findAgentOsFilesDirs(instancesDir)
        if (dirs.isEmpty()) return 0
        val payload = snapshot.toJson().toByteArray(StandardCharsets.UTF_8)
        var synced = 0
        for (dir in dirs) {
            if (publishAtomic(File(dir, CONFIG_FILE_NAME), payload)) {
                synced++
            }
        }
        return synced
    }

    fun readNewestFromInstancesRoot(instancesDir: File): AgentOsConfigSnapshot? {
        var newest: AgentOsConfigSnapshot? = null
        for (dir in findAgentOsFilesDirs(instancesDir)) {
            val file = File(dir, CONFIG_FILE_NAME)
            if (!file.isFile || file.length() > 16 * 1024) continue
            val parsed = runCatching {
                AgentOsConfigSnapshot.parseJson(file.readText(StandardCharsets.UTF_8))
            }.getOrNull() ?: continue
            if (newest == null || parsed.updatedAtMs > newest.updatedAtMs) {
                newest = parsed
            }
        }
        return newest
    }

    internal fun findAgentOsFilesDirs(instancesDir: File): List<File> {
        val instanceDirs = instancesDir.listFiles { f -> f.isDirectory && UUID_DIR.matches(f.name) }
            ?: return emptyList()
        return instanceDirs.mapNotNull { instanceDir ->
            val filesDir = File(instanceDir, AGENTOS_FILES_REL)
            runCatching {
                if (filesDir.isDirectory && filesDir.canonicalFile == filesDir.absoluteFile) filesDir else null
            }.getOrNull()
        }
    }

    private fun publishAtomic(target: File, data: ByteArray): Boolean {
        val parent = target.parentFile ?: return false
        var tmp: File? = null
        return try {
            tmp = File.createTempFile(".agentos-cfg-", ".tmp", parent)
            FileOutputStream(tmp).use { out ->
                out.write(data)
                out.fd.sync()
            }
            if (!tmp.renameTo(target)) {
                Log.w(TAG, "Failed to rename config temp file to ${target.absolutePath}")
                false
            } else {
                true
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to write AgentOS config to ${target.absolutePath}", e)
            false
        } finally {
            tmp?.delete()
        }
    }
}
