package com.hexadecinull.vineos.update

import kotlinx.serialization.json.Json

object ReleaseParser {
    const val PACKAGE_DEBUG = "com.hexadecinull.vineos.debug"
    const val PACKAGE_VOICE = "com.hexadecinull.vineos.voice"
    const val ASSET_DEBUG_APK = "wayondroid-ai-p0-debug.apk"
    const val ASSET_VOICE_APK = "wayondroid-ai-p0-voice.apk"

    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    private val p0TagCommitRegex = Regex("^p0-([0-9a-fA-F]{7,40})(?:-|$)")
    private val sha256HexRegex = Regex("^[0-9a-fA-F]{64}$")
    private val sha256LineRegex = Regex("""^([0-9a-fA-F]{64})\s+\*?(.+)$""")

    fun expectedHostApkAssetName(targetPackageName: String): String =
        if (isVoicePackage(targetPackageName)) ASSET_VOICE_APK else ASSET_DEBUG_APK

    fun isVoicePackage(packageName: String): Boolean =
        packageName.equals(PACKAGE_VOICE, ignoreCase = true) ||
            packageName.lowercase().endsWith(".voice")

    fun parseReleasesJson(rawJson: String): List<GitHubReleaseDto> =
        json.decodeFromString(rawJson)

    fun selectLatestHostRelease(
        releases: List<GitHubReleaseDto>,
        targetPackageName: String = PACKAGE_DEBUG,
    ): ReleaseCandidate? =
        selectHostReleases(releases, targetPackageName).firstOrNull()

    fun selectHostReleases(
        releases: List<GitHubReleaseDto>,
        targetPackageName: String = PACKAGE_DEBUG,
    ): List<ReleaseCandidate> =
        releases
            .asSequence()
            .filter { !it.draft }
            .mapNotNull { toCandidateOrNull(it, targetPackageName) }
            .sortedByDescending { it.publishedAt }
            .toList()

    private fun toCandidateOrNull(
        release: GitHubReleaseDto,
        targetPackageName: String,
    ): ReleaseCandidate? {
        val hostAsset = findHostApkAsset(release.assets, targetPackageName) ?: return null
        val agentOsAsset = release.assets.firstOrNull { isAgentOsApkName(it.name) }
        val buildInfoAsset = release.assets.firstOrNull { it.name.equals("BUILD_INFO.txt", ignoreCase = true) }
        val sha256Asset = release.assets.firstOrNull { it.name.equals("SHA256SUMS.txt", ignoreCase = true) }
        val deltaManifestAsset = release.assets.firstOrNull {
            it.name.equals(AgentOsDeltaPlanner.DELTA_MANIFEST_FILENAME, ignoreCase = true)
        }
        val deltaAssets = release.assets.filter { it.name.endsWith(".agdelta", ignoreCase = true) }
        val deltaAssetUrls = deltaAssets.associate { it.name to it.browserDownloadUrl }
        val deltaAssetSha256s = deltaAssets.mapNotNull { asset ->
            normalizeSha256(asset.digest)?.let { asset.name to it }
        }.toMap()
        val tagCommit = p0TagCommitRegex.find(release.tagName)?.groupValues?.getOrNull(1)?.lowercase()

        return ReleaseCandidate(
            tagName = release.tagName,
            title = release.name.ifBlank { release.tagName },
            notes = release.body,
            publishedAt = release.publishedAt,
            htmlUrl = release.htmlUrl,
            isPrerelease = release.prerelease,
            hostApkName = hostAsset.name,
            hostApkUrl = hostAsset.browserDownloadUrl,
            hostApkSize = hostAsset.size,
            hostApkSha256 = normalizeSha256(hostAsset.digest),
            buildInfoUrl = buildInfoAsset?.browserDownloadUrl,
            sha256SumsUrl = sha256Asset?.browserDownloadUrl,
            agentOsApkName = agentOsAsset?.name,
            agentOsApkUrl = agentOsAsset?.browserDownloadUrl,
            agentOsApkSize = agentOsAsset?.size,
            agentOsApkSha256 = normalizeSha256(agentOsAsset?.digest),
            agentOsDeltaManifestUrl = deltaManifestAsset?.browserDownloadUrl,
            agentOsDeltaAssetUrls = deltaAssetUrls,
            agentOsDeltaAssetSha256s = deltaAssetSha256s,
            commitSha = tagCommit,
        )
    }

    private fun findHostApkAsset(
        assets: List<GitHubAssetDto>,
        targetPackageName: String,
    ): GitHubAssetDto? {
        val apks = assets.filter { asset ->
            asset.name.endsWith(".apk", ignoreCase = true) && !isAgentOsApkName(asset.name)
        }
        if (isVoicePackage(targetPackageName)) {
            return apks.firstOrNull { it.name.equals(ASSET_VOICE_APK, ignoreCase = true) }
                ?: apks.firstOrNull { it.name.contains("voice", ignoreCase = true) }
        }
        val nonVoiceApks = apks.filterNot { it.name.contains("voice", ignoreCase = true) }
        return nonVoiceApks.firstOrNull { it.name.equals(ASSET_DEBUG_APK, ignoreCase = true) }
            ?: nonVoiceApks.firstOrNull { it.name.contains("wayondroid", ignoreCase = true) }
            ?: nonVoiceApks.firstOrNull()
    }

    fun isAgentOsApkName(name: String): Boolean =
        name.equals("AgentOS.apk", ignoreCase = true) ||
            name.lowercase().startsWith("agentos") && name.lowercase().endsWith(".apk")

    fun parseBuildInfo(text: String): BuildInfoMetadata {
        val map = linkedMapOf<String, String>()
        text.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEach
            val eq = line.indexOf('=')
            if (eq <= 0) return@forEach
            val key = line.substring(0, eq).trim().lowercase()
            val value = line.substring(eq + 1).trim()
            if (key.isNotEmpty() && value.isNotEmpty()) {
                map[key] = value
            }
        }
        val commit = (map["short_commit"] ?: map["source_commit"])?.lowercase()?.take(12)
        return BuildInfoMetadata(
            versionCode = map["version_code"]?.toIntOrNull(),
            versionName = map["version_name"],
            voiceVersionName = map["voice_version_name"],
            commitSha = commit,
            signingCertSha256 = normalizeSha256(map["signing_cert_sha256"]),
            voiceSigningCertSha256 = normalizeSha256(map["voice_signing_cert_sha256"]),
            agentOsVersionCode = map["agentos_version_code"]?.toIntOrNull(),
            agentOsVersionName = map["agentos_version_name"],
            agentOsVoskBundled = map["agentos_vosk_bundled"]?.let {
                when (it.lowercase()) {
                    "true", "1", "yes" -> true
                    "false", "0", "no" -> false
                    else -> null
                }
            },
        )
    }

    fun parseSha256Sums(text: String): Map<String, String> {
        val out = linkedMapOf<String, String>()
        text.lineSequence().forEach { rawLine ->
            val match = sha256LineRegex.matchEntire(rawLine.trim()) ?: return@forEach
            val hash = match.groupValues[1].lowercase()
            val filename = match.groupValues[2].trim().substringAfterLast('/')
            if (filename.isNotEmpty()) {
                out[filename] = hash
            }
        }
        return out
    }

    fun enrichCandidate(
        candidate: ReleaseCandidate,
        buildInfo: BuildInfoMetadata?,
        sha256Sums: Map<String, String>,
    ): ReleaseCandidate {
        val isVoiceAsset = candidate.hostApkName.contains("voice", ignoreCase = true)
        val hostSum = candidate.hostApkSha256 ?: sha256Sums[candidate.hostApkName]
        val agentOsSum = candidate.agentOsApkSha256 ?: candidate.agentOsApkName?.let { sha256Sums[it] }
        val mergedDeltaSha256s = buildMap {
            putAll(candidate.agentOsDeltaAssetSha256s)
            for (name in candidate.agentOsDeltaAssetUrls.keys) {
                sha256Sums[name]?.let { put(name, it) }
            }
        }
        val resolvedVersionName = if (isVoiceAsset) {
            buildInfo?.voiceVersionName ?: buildInfo?.versionName ?: candidate.versionName
        } else {
            buildInfo?.versionName ?: candidate.versionName
        }
        val resolvedSigningCert = if (isVoiceAsset) {
            buildInfo?.voiceSigningCertSha256 ?: candidate.signingCertSha256
        } else {
            buildInfo?.signingCertSha256 ?: candidate.signingCertSha256
        }
        return candidate.copy(
            hostApkSha256 = hostSum,
            agentOsApkSha256 = agentOsSum,
            agentOsDeltaAssetSha256s = mergedDeltaSha256s,
            versionCode = buildInfo?.versionCode ?: candidate.versionCode,
            versionName = resolvedVersionName,
            commitSha = buildInfo?.commitSha ?: candidate.commitSha,
            signingCertSha256 = resolvedSigningCert,
            agentOsVersionCode = buildInfo?.agentOsVersionCode ?: candidate.agentOsVersionCode,
            agentOsVersionName = buildInfo?.agentOsVersionName ?: candidate.agentOsVersionName,
            agentOsVoskBundled = buildInfo?.agentOsVoskBundled ?: candidate.agentOsVoskBundled,
        )
    }

    fun compareVersions(
        installedVersionCode: Int,
        installedCommitSha: String,
        candidate: ReleaseCandidate,
    ): UpdateAvailability {
        val remoteCode = candidate.versionCode
        val localCommit = normalizeCommit(installedCommitSha)
        val remoteCommit = normalizeCommit(candidate.commitSha)

        if (remoteCode != null) {
            return when {
                remoteCode > installedVersionCode -> UpdateAvailability.UPDATE_AVAILABLE
                remoteCode < installedVersionCode -> UpdateAvailability.UP_TO_DATE
                localCommit.isNotEmpty() && remoteCommit.isNotEmpty() && !commitsMatch(localCommit, remoteCommit) ->
                    UpdateAvailability.UPDATE_AVAILABLE
                else -> UpdateAvailability.UP_TO_DATE
            }
        }

        // Legacy releases (before BUILD_INFO.txt carried version_code) always had versionCode = 1.
        if (installedVersionCode > 1) {
            return UpdateAvailability.UP_TO_DATE
        }
        if (localCommit.isNotEmpty() && remoteCommit.isNotEmpty()) {
            return if (commitsMatch(localCommit, remoteCommit)) {
                UpdateAvailability.UP_TO_DATE
            } else {
                UpdateAvailability.UPDATE_AVAILABLE
            }
        }
        return UpdateAvailability.UNKNOWN_VERSION
    }

    fun normalizeSha256(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw.trim()
            .removePrefix("sha256:")
            .removePrefix("SHA256:")
            .replace(":", "")
            .trim()
        return if (sha256HexRegex.matches(cleaned)) cleaned.lowercase() else null
    }

    fun verifySha256(actualHex: String?, expectedHex: String?): Boolean {
        val actual = normalizeSha256(actualHex) ?: return false
        val expected = normalizeSha256(expectedHex) ?: return false
        return actual == expected
    }

    fun checkSignatureCompatibility(
        installedPackageName: String,
        installedCertSha256Set: Set<String>,
        apkPackageName: String?,
        apkCertSha256Set: Set<String>,
    ): SignatureCheckResult {
        if (apkPackageName.isNullOrBlank()) {
            return SignatureCheckResult.InvalidApk("无法解析安装包信息（APK 已损坏或格式异常）")
        }
        if (apkPackageName != installedPackageName) {
            return SignatureCheckResult.PackageNameMismatch(
                installedPackageName = installedPackageName,
                apkPackageName = apkPackageName,
            )
        }
        val normalizedInstalled = installedCertSha256Set.mapNotNull { normalizeSha256(it) }.toSet()
        val normalizedApk = apkCertSha256Set.mapNotNull { normalizeSha256(it) }.toSet()
        if (normalizedApk.isEmpty()) {
            return SignatureCheckResult.InvalidApk("无法读取目标 APK 签名证书")
        }
        val matched = normalizedInstalled.intersect(normalizedApk).firstOrNull()
        if (matched != null) {
            return SignatureCheckResult.Compatible(
                packageName = apkPackageName,
                certSha256 = matched,
            )
        }
        return SignatureCheckResult.SignatureMismatch(
            packageName = apkPackageName,
            installedCertSha256 = normalizedInstalled.firstOrNull().orEmpty(),
            apkCertSha256 = normalizedApk.first(),
        )
    }

    fun shortFingerprint(sha256: String?): String =
        normalizeSha256(sha256)?.take(8)?.uppercase() ?: "UNKNOWN"

    private fun normalizeCommit(sha: String?): String =
        sha?.trim()?.lowercase()?.filter { it in '0'..'9' || it in 'a'..'f' }.orEmpty()

    private fun commitsMatch(a: String, b: String): Boolean {
        val minLen = minOf(a.length, b.length)
        if (minLen < 7) return a == b
        return a.take(minLen) == b.take(minLen)
    }
}
