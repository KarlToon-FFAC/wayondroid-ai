package com.hexadecinull.vineos.update

import kotlinx.serialization.json.Json

object ReleaseParser {
    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    private val p0TagCommitRegex = Regex("^p0-([0-9a-fA-F]{7,40})(?:-|$)")
    private val sha256HexRegex = Regex("^[0-9a-fA-F]{64}$")
    private val sha256LineRegex = Regex("""^([0-9a-fA-F]{64})\s+\*?(.+)$""")

    fun parseReleasesJson(rawJson: String): List<GitHubReleaseDto> =
        json.decodeFromString(rawJson)

    fun selectLatestHostRelease(releases: List<GitHubReleaseDto>): ReleaseCandidate? =
        selectHostReleases(releases).firstOrNull()

    fun selectHostReleases(releases: List<GitHubReleaseDto>): List<ReleaseCandidate> =
        releases
            .asSequence()
            .filter { !it.draft }
            .mapNotNull { toCandidateOrNull(it) }
            .sortedByDescending { it.publishedAt }
            .toList()

    private fun toCandidateOrNull(release: GitHubReleaseDto): ReleaseCandidate? {
        val hostAsset = findHostApkAsset(release.assets) ?: return null
        val agentOsAsset = release.assets.firstOrNull { isAgentOsApkName(it.name) }
        val buildInfoAsset = release.assets.firstOrNull { it.name.equals("BUILD_INFO.txt", ignoreCase = true) }
        val sha256Asset = release.assets.firstOrNull { it.name.equals("SHA256SUMS.txt", ignoreCase = true) }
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
            commitSha = tagCommit,
        )
    }

    private fun findHostApkAsset(assets: List<GitHubAssetDto>): GitHubAssetDto? {
        val apks = assets.filter { asset ->
            asset.name.endsWith(".apk", ignoreCase = true) && !isAgentOsApkName(asset.name)
        }
        return apks.firstOrNull { it.name.equals("wayondroid-ai-p0-debug.apk", ignoreCase = true) }
            ?: apks.firstOrNull { it.name.contains("wayondroid", ignoreCase = true) }
            ?: apks.firstOrNull()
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
            commitSha = commit,
            signingCertSha256 = normalizeSha256(map["signing_cert_sha256"]),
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
        val hostSum = candidate.hostApkSha256 ?: sha256Sums[candidate.hostApkName]
        val agentOsSum = candidate.agentOsApkSha256 ?: candidate.agentOsApkName?.let { sha256Sums[it] }
        return candidate.copy(
            hostApkSha256 = hostSum,
            agentOsApkSha256 = agentOsSum,
            versionCode = buildInfo?.versionCode ?: candidate.versionCode,
            versionName = buildInfo?.versionName ?: candidate.versionName,
            commitSha = buildInfo?.commitSha ?: candidate.commitSha,
            signingCertSha256 = buildInfo?.signingCertSha256 ?: candidate.signingCertSha256,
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
            .lowercase()
        return cleaned.takeIf { sha256HexRegex.matches(it) }
    }

    fun verifySha256(actualHex: String, expectedHex: String): Boolean {
        val a = normalizeSha256(actualHex) ?: return false
        val b = normalizeSha256(expectedHex) ?: return false
        return a == b
    }

    fun shortFingerprint(sha256Hex: String?): String {
        val normalized = normalizeSha256(sha256Hex) ?: return "未知"
        return normalized.take(8).uppercase()
    }

    fun checkSignatureCompatibility(
        installedPackageName: String,
        installedCertSha256Set: Set<String>,
        apkPackageName: String?,
        apkCertSha256Set: Set<String>,
    ): SignatureCheckResult {
        if (apkPackageName.isNullOrBlank()) {
            return SignatureCheckResult.InvalidApk("无法解析安装包信息，文件可能已损坏")
        }
        val normalizedInstalled = installedCertSha256Set.mapNotNull { normalizeSha256(it) }.toSet()
        val normalizedApk = apkCertSha256Set.mapNotNull { normalizeSha256(it) }.toSet()
        if (normalizedApk.isEmpty()) {
            return SignatureCheckResult.InvalidApk("无法读取安装包签名证书")
        }
        if (apkPackageName != installedPackageName) {
            return SignatureCheckResult.PackageNameMismatch(
                installedPackageName = installedPackageName,
                apkPackageName = apkPackageName,
            )
        }
        val common = normalizedInstalled.intersect(normalizedApk).firstOrNull()
        if (common != null) {
            return SignatureCheckResult.Compatible(
                packageName = apkPackageName,
                certSha256 = common,
            )
        }
        return SignatureCheckResult.SignatureMismatch(
            packageName = apkPackageName,
            installedCertSha256 = normalizedInstalled.firstOrNull().orEmpty(),
            apkCertSha256 = normalizedApk.first(),
        )
    }

    private fun normalizeCommit(sha: String?): String =
        sha?.trim()?.lowercase()?.takeIf { it.isNotEmpty() && it != "unknown" }.orEmpty()

    private fun commitsMatch(a: String, b: String): Boolean =
        a == b || a.startsWith(b) || b.startsWith(a)
}
