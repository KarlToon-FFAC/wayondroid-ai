package com.hexadecinull.vineos.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile

object ApkVerifier {
    fun computeFileSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun getInstalledSigningCerts(context: Context): Set<String> {
        val pm = context.packageManager
        val pkgInfo = getInstalledPackageInfo(pm, context.packageName) ?: return emptySet()
        return extractCertSha256Set(pkgInfo)
    }

    fun inspectApk(context: Context, apkFile: File): SignatureCheckResult {
        if (!apkFile.isFile || apkFile.length() <= 0L) {
            return SignatureCheckResult.InvalidApk("安装包文件不存在或为空")
        }
        val pm = context.packageManager
        val archiveInfo = getArchivePackageInfo(pm, apkFile.absolutePath)
            ?: return SignatureCheckResult.InvalidApk("无法解析安装包信息，文件可能已损坏")
        val installedCerts = getInstalledSigningCerts(context)
        val apkCerts = extractCertSha256Set(archiveInfo)
        return ReleaseParser.checkSignatureCompatibility(
            installedPackageName = context.packageName,
            installedCertSha256Set = installedCerts,
            apkPackageName = archiveInfo.packageName,
            apkCertSha256Set = apkCerts,
        )
    }

    fun inspectAgentOsApk(apkFile: File): CandidateAgentOsInfo {
        if (!apkFile.isFile) return CandidateAgentOsInfo()
        val entries = runCatching {
            ZipFile(apkFile).use { zip ->
                val list = mutableListOf<String>()
                val e = zip.entries()
                while (e.hasMoreElements()) {
                    list.add(e.nextElement().name)
                }
                list
            }
        }.getOrDefault(emptyList())
        return CandidateAgentOsInfo(
            apkSizeBytes = apkFile.length(),
            hasVoskBundle = AgentOsSyncPlanner.hasVoskZipEntries(entries),
        )
    }

    @Suppress("DEPRECATION")
    private fun getInstalledPackageInfo(pm: PackageManager, packageName: String): PackageInfo? =
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
            }
        }.getOrNull()

    @Suppress("DEPRECATION")
    private fun getArchivePackageInfo(pm: PackageManager, apkPath: String): PackageInfo? =
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pm.getPackageArchiveInfo(apkPath, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                pm.getPackageArchiveInfo(apkPath, PackageManager.GET_SIGNATURES)
            }
        }.getOrNull()

    @Suppress("DEPRECATION")
    private fun extractCertSha256Set(pkgInfo: PackageInfo): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = pkgInfo.signingInfo
            when {
                signingInfo == null -> emptyList()
                signingInfo.hasMultipleSigners() -> signingInfo.apkContentsSigners?.toList().orEmpty()
                else -> signingInfo.signingCertificateHistory?.toList().orEmpty()
            }
        } else {
            pkgInfo.signatures?.toList().orEmpty()
        }
        return signatures.map { sig ->
            val digest = MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())
            digest.joinToString("") { "%02x".format(it) }
        }.toSet()
    }
}
