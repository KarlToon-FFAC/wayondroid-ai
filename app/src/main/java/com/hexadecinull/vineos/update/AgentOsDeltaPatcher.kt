package com.hexadecinull.vineos.update

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

data class DeltaHeader(
    val version: Int,
    val fromSize: Long,
    val toSize: Long,
    val fromSha256: String,
    val toSha256: String,
)

data class DeltaApplyResult(
    val fromSize: Long,
    val toSize: Long,
    val fromSha256: String,
    val toSha256: String,
)

/**
 * Pure-Kotlin streaming applier for AGD1 binary delta patches.
 *
 * Uses RandomAccessFile + bounded 64 KiB I/O buffers so reconstructing a 46+ MB
 * AgentOS.apk uses < 256 KiB heap and produces a byte-exact copy (preserving
 * V2/V3 APK signatures and offline Vosk voice pack).
 */
object AgentOsDeltaPatcher {
    private val MAGIC = byteArrayOf('A'.code.toByte(), 'G'.code.toByte(), 'D'.code.toByte(), '1'.code.toByte())
    const val SUPPORTED_VERSION = 1
    const val HEADER_SIZE = 88

    private const val OP_END = 0
    private const val OP_COPY = 1
    private const val OP_INSERT = 2
    private const val IO_BUFFER_SIZE = 64 * 1024

    fun readHeader(patchFile: File): DeltaHeader {
        if (!patchFile.isFile || patchFile.length() < HEADER_SIZE) {
            throw IOException("补丁文件不存在或长度不足（小于 $HEADER_SIZE 字节）")
        }
        FileInputStream(patchFile).use { fis ->
            val headerBytes = ByteArray(HEADER_SIZE)
            readFully(fis, headerBytes)
            return parseHeader(headerBytes)
        }
    }

    fun apply(
        baselineFile: File,
        patchFile: File,
        outputFile: File,
        onProgress: ((processedBytes: Long, totalBytes: Long) -> Unit)? = null,
    ): DeltaApplyResult {
        if (!baselineFile.isFile) {
            throw IOException("基线文件不存在：${baselineFile.name}")
        }
        if (!patchFile.isFile || patchFile.length() < HEADER_SIZE) {
            throw IOException("增量补丁文件损坏或长度不足")
        }

        val tmpOut = File(outputFile.parentFile ?: File("."), "${outputFile.name}.patch.tmp")
        tmpOut.parentFile?.mkdirs()

        try {
            BufferedInputStream(FileInputStream(patchFile), IO_BUFFER_SIZE).use { bis ->
                val headerBytes = ByteArray(HEADER_SIZE)
                readFully(bis, headerBytes)
                val header = parseHeader(headerBytes)

                val actualFromSize = baselineFile.length()
                if (actualFromSize != header.fromSize) {
                    throw IOException(
                        "基线文件大小不匹配（期望 ${header.fromSize}，实际 $actualFromSize）",
                    )
                }
                val actualFromSha = ApkVerifier.computeFileSha256(baselineFile)
                if (!actualFromSha.equals(header.fromSha256, ignoreCase = true)) {
                    throw IOException(
                        "基线文件 SHA-256 不匹配（期望 ${header.fromSha256.take(12)}，实际 ${actualFromSha.take(12)}）",
                    )
                }

                val outDigest = MessageDigest.getInstance("SHA-256")
                val ioBuf = ByteArray(IO_BUFFER_SIZE)
                var written = 0L
                var lastReportWritten = 0L
                val reportStep = (header.toSize / 50L).coerceAtLeast(256L * 1024L)

                RandomAccessFile(baselineFile, "r").use { srcRaf ->
                    DataInputStream(BufferedInputStream(GZIPInputStream(bis, IO_BUFFER_SIZE), IO_BUFFER_SIZE)).use { dis ->
                        BufferedOutputStream(FileOutputStream(tmpOut), IO_BUFFER_SIZE).use { out ->
                            var sawEnd = false
                            while (true) {
                                val op = dis.read()
                                if (op == -1) {
                                    throw IOException("补丁流提前结束（缺少 OP_END）")
                                }
                                when (op) {
                                    OP_END -> {
                                        sawEnd = true
                                        // Drain to EOF so GZIPInputStream verifies CRC32 & ISIZE trailer
                                        if (dis.read() != -1) {
                                            throw IOException("补丁流在 OP_END 后存在多余数据")
                                        }
                                        break
                                    }

                                    OP_COPY -> {
                                        val srcOffset = dis.readLong()
                                        val length = dis.readLong()
                                        if (srcOffset < 0L || length <= 0L || srcOffset + length > header.fromSize) {
                                            throw IOException("COPY 指令越界：offset=$srcOffset length=$length")
                                        }
                                        if (written + length > header.toSize) {
                                            throw IOException("COPY 指令超出目标文件大小")
                                        }
                                        srcRaf.seek(srcOffset)
                                        var rem = length
                                        while (rem > 0L) {
                                            val toRead = minOf(ioBuf.size.toLong(), rem).toInt()
                                            srcRaf.readFully(ioBuf, 0, toRead)
                                            out.write(ioBuf, 0, toRead)
                                            outDigest.update(ioBuf, 0, toRead)
                                            rem -= toRead
                                            written += toRead
                                            if (onProgress != null && written - lastReportWritten >= reportStep) {
                                                lastReportWritten = written
                                                onProgress(written, header.toSize)
                                            }
                                        }
                                    }

                                    OP_INSERT -> {
                                        val length = dis.readInt().toLong() and 0xFFFFFFFFL
                                        if (length <= 0L || written + length > header.toSize) {
                                            throw IOException("INSERT 指令长度非法：$length")
                                        }
                                        var rem = length
                                        while (rem > 0L) {
                                            val toRead = minOf(ioBuf.size.toLong(), rem).toInt()
                                            dis.readFully(ioBuf, 0, toRead)
                                            out.write(ioBuf, 0, toRead)
                                            outDigest.update(ioBuf, 0, toRead)
                                            rem -= toRead
                                            written += toRead
                                            if (onProgress != null && written - lastReportWritten >= reportStep) {
                                                lastReportWritten = written
                                                onProgress(written, header.toSize)
                                            }
                                        }
                                    }

                                    else -> throw IOException("未知补丁指令：0x%02x".format(op))
                                }
                            }
                            if (!sawEnd) {
                                throw IOException("补丁流缺少结束标记")
                            }
                        }
                    }
                }

                if (written != header.toSize) {
                    throw IOException("还原文件大小不匹配（期望 ${header.toSize}，实际 $written）")
                }
                val actualToSha = outDigest.digest().joinToString("") { "%02x".format(it) }
                if (!actualToSha.equals(header.toSha256, ignoreCase = true)) {
                    throw IOException(
                        "还原文件 SHA-256 校验失败（期望 ${header.toSha256.take(12)}，实际 ${actualToSha.take(12)}）",
                    )
                }

                onProgress?.invoke(written, header.toSize)

                if (outputFile.exists()) outputFile.delete()
                if (!tmpOut.renameTo(outputFile)) {
                    tmpOut.copyTo(outputFile, overwrite = true)
                    tmpOut.delete()
                }

                return DeltaApplyResult(
                    fromSize = header.fromSize,
                    toSize = header.toSize,
                    fromSha256 = header.fromSha256,
                    toSha256 = actualToSha,
                )
            }
        } catch (t: Throwable) {
            tmpOut.delete()
            throw t
        }
    }

    private fun parseHeader(headerBytes: ByteArray): DeltaHeader {
        for (i in MAGIC.indices) {
            if (headerBytes[i] != MAGIC[i]) {
                throw IOException("补丁格式魔数无效，不是 AGD1 补丁")
            }
        }
        val buf = ByteBuffer.wrap(headerBytes).order(ByteOrder.BIG_ENDIAN)
        buf.position(4)
        val version = buf.int
        if (version != SUPPORTED_VERSION) {
            throw IOException("不支持的 AGD1 补丁版本：$version")
        }
        val fromSize = buf.long
        val toSize = buf.long
        if (fromSize < 0L || toSize < 0L) {
            throw IOException("补丁头中的文件大小非法")
        }
        val fromShaBytes = ByteArray(32)
        val toShaBytes = ByteArray(32)
        buf.get(fromShaBytes)
        buf.get(toShaBytes)
        return DeltaHeader(
            version = version,
            fromSize = fromSize,
            toSize = toSize,
            fromSha256 = fromShaBytes.joinToString("") { "%02x".format(it) },
            toSha256 = toShaBytes.joinToString("") { "%02x".format(it) },
        )
    }

    private fun readFully(input: java.io.InputStream, dest: ByteArray) {
        var offset = 0
        while (offset < dest.size) {
            val read = input.read(dest, offset, dest.size - offset)
            if (read == -1) throw EOFException("Unexpected EOF reading AGD1 header")
            offset += read
        }
    }
}
