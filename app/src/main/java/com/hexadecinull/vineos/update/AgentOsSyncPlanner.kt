package com.hexadecinull.vineos.update

object AgentOsSyncPlanner {
    const val AGENT_OS_PACKAGE = "ai.agentos.console"
    const val VOSK_SIZE_THRESHOLD_BYTES = 10L * 1024L * 1024L

    private val versionCodeRegex = Regex("""versionCode=(\d+)""")
    private val versionNameRegex = Regex("""versionName=([^\s]+)""")

    fun parseDumpsysPackage(
        dumpsysOutput: String,
        apkPath: String? = null,
        apkSizeBytes: Long? = null,
        hasVoskFiles: Boolean? = null,
    ): GuestAgentOsInfo {
        if (dumpsysOutput.isBlank() ||
            dumpsysOutput.contains("Unable to find package", ignoreCase = true)
        ) {
            return GuestAgentOsInfo(installed = false)
        }
        val code = versionCodeRegex.find(dumpsysOutput)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val name = versionNameRegex.find(dumpsysOutput)?.groupValues?.getOrNull(1)
        val hasVosk = hasVoskFiles ?: ((apkSizeBytes ?: 0L) >= VOSK_SIZE_THRESHOLD_BYTES)
        return GuestAgentOsInfo(
            installed = code != null || !apkPath.isNullOrBlank(),
            versionCode = code,
            versionName = name,
            apkPath = apkPath,
            apkSizeBytes = apkSizeBytes,
            hasVoskBundle = hasVosk,
        )
    }

    fun hasVoskZipEntries(entryNames: Collection<String>): Boolean {
        val normalized = entryNames.map { it.lowercase() }.toSet()
        val hasModel = normalized.any { it.endsWith("assets/voice-model.zip") }
        val hasVoskLib = normalized.any { it.endsWith("libvosk.so") }
        val hasMandarinLib = normalized.any { it.endsWith("libmandarin.so") }
        return hasModel && hasVoskLib && hasMandarinLib
    }

    fun decide(
        installed: GuestAgentOsInfo,
        candidate: CandidateAgentOsInfo,
        allowSlimDowngrade: Boolean = false,
    ): AgentOsSyncDecision {
        // Protect existing offline Vosk voice pack from being overwritten by a slim Java-only APK.
        if (installed.installed && installed.hasVoskBundle && !candidate.hasVoskBundle && !allowSlimDowngrade) {
            return AgentOsSyncDecision.BlockedWouldLoseVosk(
                installedSizeBytes = installed.apkSizeBytes,
                candidateSizeBytes = candidate.apkSizeBytes,
            )
        }
        if (installed.installed &&
            installed.versionCode != null &&
            candidate.versionCode != null &&
            candidate.versionCode <= installed.versionCode
        ) {
            return AgentOsSyncDecision.AlreadyUpToDate(
                installedVersionCode = installed.versionCode,
                candidateVersionCode = candidate.versionCode,
            )
        }
        val reason = when {
            !installed.installed -> "容器内尚未安装 AgentOS，将执行首次安装"
            installed.versionCode != null && candidate.versionCode != null ->
                "将容器内 AgentOS 从 versionCode ${installed.versionCode} 升级至 ${candidate.versionCode}"
            else -> "将同步安装最新 AgentOS.apk 到容器内"
        }
        return AgentOsSyncDecision.ProceedInstall(reason)
    }
}
