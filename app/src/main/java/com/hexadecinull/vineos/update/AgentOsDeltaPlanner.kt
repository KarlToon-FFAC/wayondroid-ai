package com.hexadecinull.vineos.update

import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class AgentOsDeltaManifest(
    val format: String = "",
    val toSha256: String = "",
    val toSize: Long = 0L,
    val toVersionCode: Int? = null,
    val toVersionName: String? = null,
    val fullApkName: String = "AgentOS.apk",
    val fullApkSize: Long = 0L,
    val patches: List<AgentOsDeltaPatchEntry> = emptyList(),
)

@Serializable
data class AgentOsDeltaPatchEntry(
    val fromSha256: String = "",
    val fromSize: Long = 0L,
    val fromVersionCode: Int? = null,
    val fromTag: String = "",
    val patchName: String = "",
    val patchSize: Long = 0L,
    val patchSha256: String = "",
)

data class BaselineApkCandidate(
    val file: File,
    val sha256: String,
    val sizeBytes: Long,
    val sourceLabel: String,
)

data class ResolvedDeltaPlan(
    val baseline: BaselineApkCandidate,
    val patch: AgentOsDeltaPatchEntry,
    val patchDownloadUrl: String,
    val expectedPatchSha256: String,
    val savedBytes: Long,
)

object AgentOsDeltaPlanner {
    const val BASELINE_CACHE_FILENAME = "AgentOS-baseline.apk"
    const val DELTA_MANIFEST_FILENAME = "AGENTOS_DELTA.json"

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    private val sha256HexRegex = Regex("^[0-9a-fA-F]{64}$")

    fun parseManifest(rawJson: String): AgentOsDeltaManifest? =
        runCatching {
            val parsed = json.decodeFromString<AgentOsDeltaManifest>(rawJson)
            if (!parsed.format.equals("AGD1", ignoreCase = true)) return null
            if (!sha256HexRegex.matches(parsed.toSha256)) return null
            if (parsed.toSize <= 0L) return null
            parsed
        }.getOrNull()

    /**
     * Discovers candidate baseline AgentOS.apk files from:
     * 1. Host private cache directory (<cacheDir>/AgentOS-baseline.apk)
     * 2. Host-visible rootless instance app directories:
     *    <instanceDir>/rootless/data/app/<pkgDir>/base.apk (for ai.agentos.console)
     */
    fun findBaselineApkFiles(
        cacheDir: File?,
        instanceStorageDirs: List<File>,
    ): List<Pair<File, String>> {
        val result = mutableListOf<Pair<File, String>>()
        val seenPaths = hashSetOf<String>()

        fun addIfValid(file: File, label: String) {
            if (!file.isFile || file.length() <= 0L) return
            val canonical = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)
            if (seenPaths.add(canonical)) {
                result.add(file to label)
            }
        }

        if (cacheDir != null && cacheDir.isDirectory) {
            addIfValid(File(cacheDir, BASELINE_CACHE_FILENAME), "宿主缓存")
        }

        for (instanceDir in instanceStorageDirs) {
            val dataAppDir = File(instanceDir, "rootless/data/app")
            if (!dataAppDir.isDirectory) continue
            val pkgDirs = findAgentOsPackageDirs(dataAppDir)
            for (pkgDir in pkgDirs) {
                addIfValid(File(pkgDir, "base.apk"), "容器实例 ${instanceDir.name}")
            }
        }

        return result
    }

    fun selectDeltaPlan(
        manifest: AgentOsDeltaManifest,
        deltaAssetUrls: Map<String, String>,
        sha256Sums: Map<String, String>,
        baselineFiles: List<Pair<File, String>>,
        sha256Calculator: (File) -> String = ApkVerifier::computeFileSha256,
    ): ResolvedDeltaPlan? {
        if (manifest.patches.isEmpty() || baselineFiles.isEmpty()) return null

        val patchesByFromSha = linkedMapOf<String, AgentOsDeltaPatchEntry>()
        val validFromSizes = hashSetOf<Long>()
        for (entry in manifest.patches) {
            val normFrom = entry.fromSha256.lowercase()
            if (!sha256HexRegex.matches(normFrom)) continue
            if (entry.patchName.isBlank() || entry.patchSize <= 0L) continue
            if (manifest.fullApkSize > 0L && entry.patchSize >= manifest.fullApkSize) continue
            if (deltaAssetUrls[entry.patchName].isNullOrBlank()) continue
            patchesByFromSha.putIfAbsent(normFrom, entry)
            if (entry.fromSize > 0L) validFromSizes.add(entry.fromSize)
        }
        if (patchesByFromSha.isEmpty()) return null

        for ((file, label) in baselineFiles) {
            if (!file.isFile) continue
            val size = file.length()
            if (size <= 0L) continue
            if (validFromSizes.isNotEmpty() && size !in validFromSizes) continue

            val sha = runCatching { sha256Calculator(file).lowercase() }.getOrNull() ?: continue
            val patch = patchesByFromSha[sha] ?: continue
            val url = deltaAssetUrls[patch.patchName] ?: continue
            val expectedPatchSha = (sha256Sums[patch.patchName] ?: patch.patchSha256).lowercase()
            if (!sha256HexRegex.matches(expectedPatchSha)) continue

            val fullSize = manifest.fullApkSize.takeIf { it > 0L } ?: manifest.toSize
            val savedBytes = (fullSize - patch.patchSize).coerceAtLeast(0L)
            return ResolvedDeltaPlan(
                baseline = BaselineApkCandidate(
                    file = file,
                    sha256 = sha,
                    sizeBytes = size,
                    sourceLabel = label,
                ),
                patch = patch,
                patchDownloadUrl = url,
                expectedPatchSha256 = expectedPatchSha,
                savedBytes = savedBytes,
            )
        }
        return null
    }

    private fun findAgentOsPackageDirs(dataAppDir: File): List<File> {
        val matches = mutableListOf<File>()
        val topChildren = dataAppDir.listFiles() ?: return matches
        for (child in topChildren) {
            if (!child.isDirectory) continue
            if (isAgentOsDirName(child.name)) {
                matches.add(child)
                continue
            }
            // Android 11+ layout: /data/app/~~random==/ai.agentos.console-random==/base.apk
            val nested = child.listFiles() ?: continue
            for (sub in nested) {
                if (sub.isDirectory && isAgentOsDirName(sub.name)) {
                    matches.add(sub)
                }
            }
        }
        return matches
    }

    private fun isAgentOsDirName(name: String): Boolean =
        name == AgentOsSyncPlanner.AGENT_OS_PACKAGE ||
            name.startsWith("${AgentOsSyncPlanner.AGENT_OS_PACKAGE}-")
}
