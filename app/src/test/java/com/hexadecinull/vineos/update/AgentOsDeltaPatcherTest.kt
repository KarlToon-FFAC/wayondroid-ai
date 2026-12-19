package com.hexadecinull.vineos.update

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Random
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AgentOsDeltaPatcherTest {

    private fun buildManualPatch(
        baseline: ByteArray,
        target: ByteArray,
        overrideToSha: ByteArray? = null,
        opsWriter: (DataOutputStream) -> Unit,
    ): ByteArray {
        val fromSha = MessageDigest.getInstance("SHA-256").digest(baseline)
        val toSha = overrideToSha ?: MessageDigest.getInstance("SHA-256").digest(target)

        val header = ByteBuffer.allocate(AgentOsDeltaPatcher.HEADER_SIZE)
            .order(ByteOrder.BIG_ENDIAN)
            .put("AGD1".toByteArray(Charsets.US_ASCII))
            .putInt(1)
            .putLong(baseline.size.toLong())
            .putLong(target.size.toLong())
            .put(fromSha)
            .put(toSha)
            .array()

        val gzOut = ByteArrayOutputStream()
        GZIPOutputStream(gzOut).use { gz ->
            DataOutputStream(gz).use { dos ->
                opsWriter(dos)
                dos.writeByte(0) // OP_END
            }
        }
        return header + gzOut.toByteArray()
    }

    @Test
    fun applyReconstructsByteExactOutputUsingCopyAndInsert() {
        val tmpDir = Files.createTempDirectory("agd1-kotlin-test").toFile()
        try {
            val rng = Random(12345L)
            val sharedChunk = ByteArray(150 * 1024).also { rng.nextBytes(it) }
            val baseline = "HEADER_V1_".toByteArray() + sharedChunk + "_TAIL_V1".toByteArray()
            val newHeader = "HEADER_V2_LONGER_".toByteArray()
            val newTail = "_TAIL_V2_END".toByteArray()
            val target = newHeader + sharedChunk + newTail

            val baseFile = File(tmpDir, "base.apk").apply { writeBytes(baseline) }
            val patchBytes = buildManualPatch(baseline, target) { dos ->
                dos.writeByte(2) // OP_INSERT
                dos.writeInt(newHeader.size)
                dos.write(newHeader)
                dos.writeByte(1) // OP_COPY
                dos.writeLong(10L)
                dos.writeLong(sharedChunk.size.toLong())
                dos.writeByte(2) // OP_INSERT
                dos.writeInt(newTail.size)
                dos.write(newTail)
            }
            val patchFile = File(tmpDir, "delta.agdelta").apply { writeBytes(patchBytes) }
            val outFile = File(tmpDir, "rebuilt.apk")

            val result = AgentOsDeltaPatcher.apply(baseFile, patchFile, outFile)
            assertEquals(target.size.toLong(), result.toSize)
            assertArrayEquals(target, outFile.readBytes())
            assertEquals(ApkVerifier.computeFileSha256(outFile), result.toSha256)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun crossLanguageCompatibilityKotlinAppliesPythonGeneratedPatch() {
        val scriptPath = findDeltaScript()
            ?: throw AssertionError("Cannot locate scripts/agentos/delta/agentos_delta.py")
        val tmpDir = Files.createTempDirectory("agd1-crosslang-test").toFile()
        try {
            val rng = Random(2026L)
            val voiceModel = ByteArray(1024 * 1024).also { rng.nextBytes(it) }
            val voskLib = ByteArray(256 * 1024).also { rng.nextBytes(it) }
            val mandarinLib = ByteArray(64 * 1024).also { rng.nextBytes(it) }

            val oldApk = File(tmpDir, "old.apk")
            val newApk = File(tmpDir, "new.apk")
            val patchFile = File(tmpDir, "py.agdelta")
            val rebuiltApk = File(tmpDir, "rebuilt.apk")

            writeMockAgentOsApk(oldApk, "manifest-v1", ByteArray(24 * 1024).also { rng.nextBytes(it) }, voiceModel, voskLib, mandarinLib)
            writeMockAgentOsApk(newApk, "manifest-v2-updated", ByteArray(28 * 1024).also { rng.nextBytes(it) }, voiceModel, voskLib, mandarinLib)

            val proc = ProcessBuilder(
                "python3",
                scriptPath.absolutePath,
                "diff",
                oldApk.absolutePath,
                newApk.absolutePath,
                patchFile.absolutePath,
            ).redirectErrorStream(true).start()
            val output = proc.inputStream.bufferedReader().readText()
            assertEquals("python3 diff failed: $output", 0, proc.waitFor())
            assertTrue("Expected compact delta patch (< 100 KB), got ${patchFile.length()}", patchFile.length() < 100 * 1024)

            val applyResult = AgentOsDeltaPatcher.apply(oldApk, patchFile, rebuiltApk)
            assertEquals(newApk.length(), applyResult.toSize)
            assertEquals(ApkVerifier.computeFileSha256(newApk), applyResult.toSha256)
            assertArrayEquals(newApk.readBytes(), rebuiltApk.readBytes())

            // Verify Vosk integrity preserved in reconstructed APK
            val inspected = ApkVerifier.inspectAgentOsApk(rebuiltApk)
            assertTrue("Reconstructed APK must retain offline Vosk bundle", inspected.hasVoskBundle)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun applyRejectsWrongBaselineSha256AndLeavesNoOutput() {
        val tmpDir = Files.createTempDirectory("agd1-wrongbase-test").toFile()
        try {
            val baseline = "baseline-content-123456".toByteArray()
            val wrongBaseline = "WRONGLIN-content-123456".toByteArray()
            val target = "target-content-abcdef".toByteArray()

            val wrongFile = File(tmpDir, "wrong.apk").apply { writeBytes(wrongBaseline) }
            val patchFile = File(tmpDir, "p.agdelta").apply {
                writeBytes(
                    buildManualPatch(baseline, target) { dos ->
                        dos.writeByte(2)
                        dos.writeInt(target.size)
                        dos.write(target)
                    },
                )
            }
            val outFile = File(tmpDir, "out.apk")

            try {
                AgentOsDeltaPatcher.apply(wrongFile, patchFile, outFile)
                fail("Expected IOException on baseline mismatch")
            } catch (_: IOException) {
                // expected
            }
            assertFalse(outFile.exists())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun applyRejectsCorruptedPatchTrailerOrWrongTargetSha256() {
        val tmpDir = Files.createTempDirectory("agd1-corrupt-test").toFile()
        try {
            val baseline = "base-data-0000".toByteArray()
            val target = "target-data-1111".toByteArray()
            val baseFile = File(tmpDir, "base.apk").apply { writeBytes(baseline) }

            val badShaPatch = File(tmpDir, "badsha.agdelta").apply {
                writeBytes(
                    buildManualPatch(
                        baseline = baseline,
                        target = target,
                        overrideToSha = ByteArray(32) { 0x55 },
                        opsWriter = { dos ->
                            dos.writeByte(2)
                            dos.writeInt(target.size)
                            dos.write(target)
                        },
                    ),
                )
            }
            val out1 = File(tmpDir, "out1.apk")
            try {
                AgentOsDeltaPatcher.apply(baseFile, badShaPatch, out1)
                fail("Expected IOException on target SHA mismatch")
            } catch (_: IOException) {
                // expected
            }
            assertFalse(out1.exists())

            val raw = buildManualPatch(baseline, target) { dos ->
                dos.writeByte(2)
                dos.writeInt(target.size)
                dos.write(target)
            }
            raw[raw.size - 5] = (raw[raw.size - 5].toInt() xor 0xFF).toByte()
            val corruptPatch = File(tmpDir, "corrupt.agdelta").apply { writeBytes(raw) }
            val out2 = File(tmpDir, "out2.apk")
            try {
                AgentOsDeltaPatcher.apply(baseFile, corruptPatch, out2)
                fail("Expected IOException on corrupted GZIP trailer")
            } catch (_: IOException) {
                // expected
            }
            assertFalse(out2.exists())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    private fun writeMockAgentOsApk(
        dest: File,
        manifestText: String,
        dexBytes: ByteArray,
        voiceModel: ByteArray,
        voskLib: ByteArray,
        mandarinLib: ByteArray,
    ) {
        ZipOutputStream(dest.outputStream().buffered()).use { zos ->
            fun addEntry(name: String, data: ByteArray) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
            addEntry("AndroidManifest.xml", manifestText.toByteArray())
            addEntry("classes.dex", dexBytes)
            addEntry("assets/voice-model.zip", voiceModel)
            addEntry("lib/arm64-v8a/libvosk.so", voskLib)
            addEntry("lib/arm64-v8a/libmandarin.so", mandarinLib)
        }
    }

    private fun findDeltaScript(): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        repeat(5) {
            if (dir != null) {
                val candidate = File(dir, "scripts/agentos/delta/agentos_delta.py")
                if (candidate.isFile) return candidate
                dir = dir!!.parentFile
            }
        }
        return null
    }
}
