package com.hexadecinull.vineos.domain.apk

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.zip.ZipFile
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Singleton
class LocalApkInspector @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val stagingDir: File
        get() = File(context.cacheDir, "picked-apks").also { it.mkdirs() }

    suspend fun inspectUri(uri: Uri): Result<ParsedApkMetadata> = withContext(Dispatchers.IO) {
        val displayName = resolveDisplayName(uri) ?: "selected.apk"
        val tempFile = File(stagingDir, "${UUID.randomUUID()}.apk")
        runCatching {
            val stream = context.contentResolver.openInputStream(uri)
                ?: throw IOException("无法读取所选文件：$displayName")
            stream.use { input ->
                tempFile.outputStream().buffered().use { output ->
                    input.copyTo(output)
                }
            }
            if (tempFile.length() <= 0L) {
                throw IOException("所选文件为空：$displayName")
            }
            validateZipHasManifest(tempFile, displayName)
            inspectApkFile(tempFile, displayName)
        }.onFailure {
            tempFile.delete()
        }
    }

    fun inspectApkFile(apkFile: File, displayFileName: String = apkFile.name): ParsedApkMetadata {
        val pm = context.packageManager
        val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageArchiveInfo(apkFile.path, PackageManager.PackageInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(apkFile.path, 0)
        } ?: throw IOException("无法解析为有效的 Android APK：$displayFileName")

        val appInfo = pkgInfo.applicationInfo
        if (appInfo != null) {
            appInfo.sourceDir = apkFile.path
            appInfo.publicSourceDir = apkFile.path
        }
        val appName = runCatching {
            appInfo?.loadLabel(pm)?.toString()?.trim()
        }.getOrNull().orEmpty().ifBlank { pkgInfo.packageName }

        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pkgInfo.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            pkgInfo.versionCode.toLong()
        }
        val versionName = pkgInfo.versionName?.takeIf { it.isNotBlank() } ?: "-"
        val sha256 = PendingApkQueueStore.sha256OfFile(apkFile)

        return ParsedApkMetadata(
            displayFileName = displayFileName,
            tempFile = apkFile,
            appName = appName,
            packageName = pkgInfo.packageName,
            versionName = versionName,
            versionCode = versionCode,
            sizeBytes = apkFile.length(),
            sha256 = sha256,
        )
    }

    fun cleanupTempFiles(files: Collection<File>) {
        files.forEach { file ->
            if (file.parentFile == stagingDir) {
                file.delete()
            }
        }
    }

    private fun validateZipHasManifest(file: File, displayName: String) {
        val valid = runCatching {
            ZipFile(file).use { zip ->
                zip.getEntry("AndroidManifest.xml") != null
            }
        }.getOrDefault(false)
        if (!valid) {
            throw IOException("所选文件不是有效的 APK 安装包（缺少 AndroidManifest.xml）：$displayName")
        }
    }

    private fun resolveDisplayName(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) cursor.getString(idx) else null
            } else {
                null
            }
        }
    }.getOrNull()?.takeIf { it.isNotBlank() }
}
