package com.hexadecinull.vineos.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.hexadecinull.vineos.BuildConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

data class UpdateCheckOutcome(
    val candidate: ReleaseCandidate,
    val availability: UpdateAvailability,
)

data class AgentOsDownloadResult(
    val apkFile: File,
    val usedDelta: Boolean,
    val downloadedBytes: Long,
    val savedBytes: Long,
    val fallbackReason: String? = null,
)

sealed interface DownloadOutcome {
    data class Ready(
        val apkFile: File,
        val certSha256: String,
    ) : DownloadOutcome

    data class SignatureConflict(
        val installedCertSha256: String,
        val apkCertSha256: String,
    ) : DownloadOutcome
}

@Singleton
class AppUpdateManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val httpClient: OkHttpClient,
) {
    private val releasesUrl: String
        get() = "https://api.github.com/repos/${BuildConfig.GITHUB_REPO}/releases?per_page=20"

    private val updatesDir: File
        get() = File(context.cacheDir, "updates").apply { mkdirs() }

    private val agentOsBaselineCacheDir: File
        get() = File(context.filesDir, "agentos-cache").apply { mkdirs() }

    fun getInstalledCertShortFingerprint(): String {
        val cert = ApkVerifier.getInstalledSigningCerts(context).firstOrNull()
        return ReleaseParser.shortFingerprint(cert)
    }

    fun canRequestPackageInstalls(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()

    fun createUnknownSourcesIntent(): Intent =
        Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun createInstallIntent(apkFile: File): Intent {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile,
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    suspend fun checkForUpdate(): Result<UpdateCheckOutcome> = withContext(Dispatchers.IO) {
        runCatching {
            val rawJson = fetchText(releasesUrl, isGitHubApi = true)
            val releases = ReleaseParser.parseReleasesJson(rawJson)
            val targetPackage = context.packageName
            val baseCandidate = ReleaseParser.selectLatestHostRelease(releases, targetPackageName = targetPackage)
                ?: throw IOException(
                    "未找到匹配当前应用（${targetPackage}）的可安装发布版本（${ReleaseParser.expectedHostApkAssetName(targetPackage)}）",
                )

            val buildInfo = baseCandidate.buildInfoUrl?.let { url ->
                runCatching { ReleaseParser.parseBuildInfo(fetchText(url, isGitHubApi = false)) }.getOrNull()
            }
            val sha256Sums = baseCandidate.sha256SumsUrl?.let { url ->
                runCatching { ReleaseParser.parseSha256Sums(fetchText(url, isGitHubApi = false)) }.getOrDefault(emptyMap())
            }.orEmpty()

            val enriched = ReleaseParser.enrichCandidate(baseCandidate, buildInfo, sha256Sums)
            val availability = ReleaseParser.compareVersions(
                installedVersionCode = BuildConfig.VERSION_CODE,
                installedCommitSha = BuildConfig.GIT_COMMIT_SHA,
                candidate = enriched,
            )
            UpdateCheckOutcome(candidate = enriched, availability = availability)
        }
    }

    suspend fun downloadAndVerifyHostApk(
        candidate: ReleaseCandidate,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): DownloadOutcome = withContext(Dispatchers.IO) {
        cleanOldUpdateFiles(prefix = "host-")
        val safeTag = candidate.tagName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val targetFile = File(updatesDir, "host-${safeTag}.apk")
        val partFile = File(updatesDir, "host-${safeTag}.apk.part")

        try {
            downloadFile(
                url = candidate.hostApkUrl,
                destFile = partFile,
                fallbackTotalBytes = candidate.hostApkSize,
                onProgress = onProgress,
            )

            val expectedSha = candidate.hostApkSha256
            if (!expectedSha.isNullOrBlank()) {
                val actualSha = ApkVerifier.computeFileSha256(partFile)
                if (!ReleaseParser.verifySha256(actualSha, expectedSha)) {
                    partFile.delete()
                    throw IOException(
                        "安装包 SHA-256 校验失败，已自动删除损坏文件（期望 ${expectedSha.take(8)}，实际 ${actualSha.take(8)}）",
                    )
                }
            }

            if (targetFile.exists()) targetFile.delete()
            if (!partFile.renameTo(targetFile)) {
                partFile.copyTo(targetFile, overwrite = true)
                partFile.delete()
            }

            when (val sig = ApkVerifier.inspectApk(context, targetFile)) {
                is SignatureCheckResult.Compatible -> DownloadOutcome.Ready(targetFile, sig.certSha256)
                is SignatureCheckResult.SignatureMismatch -> DownloadOutcome.SignatureConflict(
                    installedCertSha256 = sig.installedCertSha256,
                    apkCertSha256 = sig.apkCertSha256,
                )
                is SignatureCheckResult.PackageNameMismatch -> {
                    targetFile.delete()
                    throw IOException(
                        "安装包包名不一致：当前为 ${sig.installedPackageName}，下载包为 ${sig.apkPackageName}",
                    )
                }
                is SignatureCheckResult.InvalidApk -> {
                    targetFile.delete()
                    throw IOException(sig.reason)
                }
            }
        } catch (t: Throwable) {
            partFile.delete()
            throw t
        }
    }

    suspend fun downloadAndVerifyAgentOsApkWithDelta(
        candidate: ReleaseCandidate,
        instanceStorageDirs: List<File>,
        onDownloadProgress: (downloadedBytes: Long, totalBytes: Long, isDelta: Boolean, savedBytes: Long, note: String?) -> Unit,
        onPatchProgress: (processedBytes: Long, totalBytes: Long) -> Unit,
    ): AgentOsDownloadResult = withContext(Dispatchers.IO) {
        val fullUrl = candidate.agentOsApkUrl ?: throw IOException("当前 Release 未附带 AgentOS.apk")
        cleanOldUpdateFiles(prefix = "agentos-")
        val safeTag = candidate.tagName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val targetFile = File(updatesDir, "agentos-${safeTag}.apk")

        var fallbackReason: String? = null
        val manifestUrl = candidate.agentOsDeltaManifestUrl
        if (!manifestUrl.isNullOrBlank() && candidate.agentOsDeltaAssetUrls.isNotEmpty()) {
            val patchFile = File(updatesDir, "agentos-delta-${safeTag}.agdelta")
            try {
                val manifestRaw = fetchText(manifestUrl, isGitHubApi = false)
                val manifest = AgentOsDeltaPlanner.parseManifest(manifestRaw)
                if (manifest != null) {
                    val expectedFullSha = candidate.agentOsApkSha256
                    if (!expectedFullSha.isNullOrBlank() &&
                        !ReleaseParser.verifySha256(manifest.toSha256, expectedFullSha)
                    ) {
                        throw IOException("增量清单目标摘要与 Release 不一致")
                    }
                    val baselines = AgentOsDeltaPlanner.findBaselineApkFiles(
                        cacheDir = agentOsBaselineCacheDir,
                        instanceStorageDirs = instanceStorageDirs,
                    )
                    val plan = AgentOsDeltaPlanner.selectDeltaPlan(
                        manifest = manifest,
                        deltaAssetUrls = candidate.agentOsDeltaAssetUrls,
                        sha256Sums = candidate.agentOsDeltaAssetSha256s,
                        baselineFiles = baselines,
                    )
                    if (plan != null) {
                        onDownloadProgress(0L, plan.patch.patchSize, true, plan.savedBytes, null)
                        downloadFile(
                            url = plan.patchDownloadUrl,
                            destFile = patchFile,
                            fallbackTotalBytes = plan.patch.patchSize,
                        ) { downloaded, total ->
                            onDownloadProgress(downloaded, total, true, plan.savedBytes, null)
                        }
                        val actualPatchSha = ApkVerifier.computeFileSha256(patchFile)
                        if (!ReleaseParser.verifySha256(actualPatchSha, plan.expectedPatchSha256)) {
                            throw IOException("增量补丁 SHA-256 校验失败")
                        }
                        onPatchProgress(0L, manifest.toSize)
                        AgentOsDeltaPatcher.apply(
                            baselineFile = plan.baseline.file,
                            patchFile = patchFile,
                            outputFile = targetFile,
                            onProgress = onPatchProgress,
                        )
                        val targetSha = ApkVerifier.computeFileSha256(targetFile)
                        val requiredSha = candidate.agentOsApkSha256 ?: manifest.toSha256
                        if (!ReleaseParser.verifySha256(targetSha, requiredSha)) {
                            throw IOException("还原后 AgentOS.apk 校验失败")
                        }
                        if (candidate.agentOsVoskBundled == true) {
                            val inspected = ApkVerifier.inspectAgentOsApk(targetFile)
                            if (!inspected.hasVoskBundle) {
                                throw IOException("还原后 AgentOS.apk 缺少离线 Vosk 语音包")
                            }
                        }
                        patchFile.delete()
                        updateBaselineCache(targetFile)
                        return@withContext AgentOsDownloadResult(
                            apkFile = targetFile,
                            usedDelta = true,
                            downloadedBytes = plan.patch.patchSize,
                            savedBytes = plan.savedBytes,
                        )
                    }
                }
            } catch (e: CancellationException) {
                patchFile.delete()
                targetFile.delete()
                throw e
            } catch (t: Throwable) {
                patchFile.delete()
                targetFile.delete()
                fallbackReason = t.message?.take(60) ?: "增量还原异常"
            }
        }

        val fallbackNote = fallbackReason?.let { "增量更新不可用（$it），已自动回退全量下载" }
        onDownloadProgress(0L, candidate.agentOsApkSize ?: 0L, false, 0L, fallbackNote)
        val fullFile = downloadFullAgentOsApkInternal(
            url = fullUrl,
            targetFile = targetFile,
            fallbackTotalBytes = candidate.agentOsApkSize ?: 0L,
            expectedSha = candidate.agentOsApkSha256,
        ) { downloaded, total ->
            onDownloadProgress(downloaded, total, false, 0L, fallbackNote)
        }
        updateBaselineCache(fullFile)
        AgentOsDownloadResult(
            apkFile = fullFile,
            usedDelta = false,
            downloadedBytes = fullFile.length(),
            savedBytes = 0L,
            fallbackReason = fallbackReason,
        )
    }

    private fun updateBaselineCache(verifiedApk: File) {
        runCatching {
            val dir = agentOsBaselineCacheDir
            val cacheFile = File(dir, AgentOsDeltaPlanner.BASELINE_CACHE_FILENAME)
            val tmpFile = File(dir, "${AgentOsDeltaPlanner.BASELINE_CACHE_FILENAME}.tmp")
            verifiedApk.copyTo(tmpFile, overwrite = true)
            if (cacheFile.exists()) cacheFile.delete()
            if (!tmpFile.renameTo(cacheFile)) {
                tmpFile.copyTo(cacheFile, overwrite = true)
                tmpFile.delete()
            }
            dir.listFiles()?.forEach { f ->
                if (f.isFile && f.name != AgentOsDeltaPlanner.BASELINE_CACHE_FILENAME) {
                    f.delete()
                }
            }
        }
    }

    private suspend fun downloadFullAgentOsApkInternal(
        url: String,
        targetFile: File,
        fallbackTotalBytes: Long,
        expectedSha: String?,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): File {
        val partFile = File(targetFile.parentFile ?: updatesDir, "${targetFile.name}.part")
        return try {
            downloadFile(
                url = url,
                destFile = partFile,
                fallbackTotalBytes = fallbackTotalBytes,
                onProgress = onProgress,
            )
            if (!expectedSha.isNullOrBlank()) {
                val actualSha = ApkVerifier.computeFileSha256(partFile)
                if (!ReleaseParser.verifySha256(actualSha, expectedSha)) {
                    partFile.delete()
                    throw IOException(
                        "AgentOS.apk SHA-256 校验失败（期望 ${expectedSha.take(8)}，实际 ${actualSha.take(8)}）",
                    )
                }
            }
            if (targetFile.exists()) targetFile.delete()
            if (!partFile.renameTo(targetFile)) {
                partFile.copyTo(targetFile, overwrite = true)
                partFile.delete()
            }
            targetFile
        } catch (t: Throwable) {
            partFile.delete()
            throw t
        }
    }

    suspend fun downloadAndVerifyAgentOsApk(
        candidate: ReleaseCandidate,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val url = candidate.agentOsApkUrl ?: throw IOException("当前 Release 未附带 AgentOS.apk")
        cleanOldUpdateFiles(prefix = "agentos-")
        val safeTag = candidate.tagName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val targetFile = File(updatesDir, "agentos-${safeTag}.apk")
        val partFile = File(updatesDir, "agentos-${safeTag}.apk.part")

        try {
            downloadFile(
                url = url,
                destFile = partFile,
                fallbackTotalBytes = candidate.agentOsApkSize ?: 0L,
                onProgress = onProgress,
            )
            val expectedSha = candidate.agentOsApkSha256
            if (!expectedSha.isNullOrBlank()) {
                val actualSha = ApkVerifier.computeFileSha256(partFile)
                if (!ReleaseParser.verifySha256(actualSha, expectedSha)) {
                    partFile.delete()
                    throw IOException(
                        "AgentOS.apk SHA-256 校验失败（期望 ${expectedSha.take(8)}，实际 ${actualSha.take(8)}）",
                    )
                }
            }
            if (targetFile.exists()) targetFile.delete()
            if (!partFile.renameTo(targetFile)) {
                partFile.copyTo(targetFile, overwrite = true)
                partFile.delete()
            }
            targetFile
        } catch (t: Throwable) {
            partFile.delete()
            throw t
        }
    }

    private fun cleanOldUpdateFiles(prefix: String) {
        updatesDir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.startsWith(prefix)) {
                file.delete()
            }
        }
    }

    private fun fetchText(url: String, isGitHubApi: Boolean): String {
        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", "Wayondroid-AI-Updater/${BuildConfig.VERSION_NAME}")
        if (isGitHubApi) {
            reqBuilder.header("Accept", "application/vnd.github+json")
            reqBuilder.header("X-GitHub-Api-Version", "2022-11-28")
        }
        httpClient.newCall(reqBuilder.build()).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("请求失败（HTTP ${response.code}）：${response.message}")
            }
            return response.body.string()
        }
    }

    private suspend fun downloadFile(
        url: String,
        destFile: File,
        fallbackTotalBytes: Long,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "Wayondroid-AI-Updater/${BuildConfig.VERSION_NAME}")
            .build()
        val call = httpClient.newCall(request)
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("下载失败（HTTP ${response.code}）")
                }
                val body = response.body
                val contentLength = body.contentLength().takeIf { it > 0L } ?: fallbackTotalBytes
                var downloaded = 0L
                var lastReportMs = 0L
                body.byteStream().use { input ->
                    destFile.outputStream().buffered().use { output ->
                        val buffer = ByteArray(32 * 1024)
                        while (true) {
                            coroutineContext.ensureActive()
                            val count = input.read(buffer)
                            if (count <= 0) break
                            output.write(buffer, 0, count)
                            downloaded += count
                            val now = System.currentTimeMillis()
                            if (now - lastReportMs >= 100L || downloaded == contentLength) {
                                lastReportMs = now
                                onProgress(downloaded, contentLength)
                            }
                        }
                    }
                }
                onProgress(downloaded, contentLength.coerceAtLeast(downloaded))
            }
        } catch (t: Throwable) {
            call.cancel()
            throw t
        }
    }
}
