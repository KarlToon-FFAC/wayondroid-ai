package com.hexadecinull.vineos.update

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentOsDeltaPlannerTest {

    private val fromSha = "a".repeat(64)
    private val toSha = "b".repeat(64)
    private val patchSha = "c".repeat(64)
    private val patchName = "agentos-delta-aaaaaaaaaaaa-to-bbbbbbbbbbbb.agdelta"

    @Test
    fun parseManifestValidatesAgd1SchemaAndRejectsMalformedManifests() {
        val raw = """
            {
              "format": "AGD1",
              "toSha256": "$toSha",
              "toSize": 46560004,
              "toVersionCode": 10018,
              "toVersionName": "0.1.0-p0.18",
              "fullApkName": "AgentOS.apk",
              "fullApkSize": 46560004,
              "patches": [
                {
                  "fromSha256": "$fromSha",
                  "fromSize": 46569357,
                  "fromVersionCode": 10017,
                  "fromTag": "p0-old",
                  "patchName": "$patchName",
                  "patchSize": 11630,
                  "patchSha256": "$patchSha"
                }
              ]
            }
        """.trimIndent()

        val manifest = AgentOsDeltaPlanner.parseManifest(raw)
        assertNotNull(manifest)
        assertEquals("AGD1", manifest!!.format)
        assertEquals(1, manifest.patches.size)
        assertEquals(11630L, manifest.patches.first().patchSize)

        assertNull(AgentOsDeltaPlanner.parseManifest("""{"format":"UNKNOWN","toSha256":"$toSha","toSize":100}"""))
        assertNull(AgentOsDeltaPlanner.parseManifest("""{"format":"AGD1","toSha256":"short","toSize":100}"""))
        assertNull(AgentOsDeltaPlanner.parseManifest("not-json"))
    }

    @Test
    fun findBaselineApkFilesDiscoversHostCacheAndRootlessInstanceBaseApks() {
        val tmpDir = Files.createTempDirectory("delta-baseline-scan").toFile()
        try {
            val cacheDir = File(tmpDir, "agentos-cache").apply { mkdirs() }
            val cachedApk = File(cacheDir, AgentOsDeltaPlanner.BASELINE_CACHE_FILENAME).apply {
                writeBytes(ByteArray(1024) { 1 })
            }

            val inst1 = File(tmpDir, "instance-1")
            val inst1Apk = File(inst1, "rootless/data/app/~~abc123==/ai.agentos.console-def456==/base.apk").apply {
                parentFile?.mkdirs()
                writeBytes(ByteArray(2048) { 2 })
            }

            val inst2 = File(tmpDir, "instance-2")
            val inst2Apk = File(inst2, "rootless/data/app/ai.agentos.console/base.apk").apply {
                parentFile?.mkdirs()
                writeBytes(ByteArray(3072) { 3 })
            }

            val found = AgentOsDeltaPlanner.findBaselineApkFiles(cacheDir, listOf(inst1, inst2))
            assertEquals(3, found.size)
            assertEquals(cachedApk.canonicalPath, found[0].first.canonicalPath)
            assertEquals("宿主缓存", found[0].second)
            assertEquals(inst1Apk.canonicalPath, found[1].first.canonicalPath)
            assertEquals(inst2Apk.canonicalPath, found[2].first.canonicalPath)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun selectDeltaPlanMatchesBaselineAndFallsBackToNullWhenUnmatched() {
        val tmpDir = Files.createTempDirectory("delta-plan-select").toFile()
        try {
            val baselineFile = File(tmpDir, "base.apk").apply { writeBytes(ByteArray(4096) { 7 }) }
            val actualFromSha = ApkVerifier.computeFileSha256(baselineFile)

            val manifest = AgentOsDeltaManifest(
                format = "AGD1",
                toSha256 = toSha,
                toSize = 46_560_004L,
                fullApkName = "AgentOS.apk",
                fullApkSize = 46_560_004L,
                patches = listOf(
                    AgentOsDeltaPatchEntry(
                        fromSha256 = actualFromSha,
                        fromSize = baselineFile.length(),
                        fromVersionCode = 10017,
                        fromTag = "p0-prev",
                        patchName = patchName,
                        patchSize = 12_000L,
                        patchSha256 = patchSha,
                    ),
                ),
            )
            val urls = mapOf(patchName to "https://example.com/$patchName")
            val sumsOverride = "d".repeat(64)

            val plan = AgentOsDeltaPlanner.selectDeltaPlan(
                manifest = manifest,
                deltaAssetUrls = urls,
                sha256Sums = mapOf(patchName to sumsOverride),
                baselineFiles = listOf(baselineFile to "宿主缓存"),
            )
            assertNotNull(plan)
            assertEquals(sumsOverride, plan!!.expectedPatchSha256)
            assertEquals(46_560_004L - 12_000L, plan.savedBytes)
            assertEquals("https://example.com/$patchName", plan.patchDownloadUrl)

            val unmatchedFile = File(tmpDir, "other.apk").apply { writeBytes(ByteArray(4096) { 9 }) }
            val noPlan = AgentOsDeltaPlanner.selectDeltaPlan(
                manifest = manifest,
                deltaAssetUrls = urls,
                sha256Sums = emptyMap(),
                baselineFiles = listOf(unmatchedFile to "容器实例 inst"),
            )
            assertNull(noPlan)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun releaseParserExtractsAgentOsDeltaManifestAndMergesSha256Sums() {
        val release = GitHubReleaseDto(
            tagName = "p0-123456789abc-999-1",
            name = "AgentOS P0 0.1.0-p0.18",
            publishedAt = "2026-12-19T03:00:00Z",
            prerelease = true,
            assets = listOf(
                GitHubAssetDto("wayondroid-ai-p0-voice.apk", 10_000_000L, null, "https://dl/voice.apk"),
                GitHubAssetDto("AgentOS.apk", 46_560_004L, null, "https://dl/AgentOS.apk"),
                GitHubAssetDto("AGENTOS_DELTA.json", 1_024L, null, "https://dl/AGENTOS_DELTA.json"),
                GitHubAssetDto(patchName, 11_630L, null, "https://dl/$patchName"),
                GitHubAssetDto("SHA256SUMS.txt", 512L, null, "https://dl/SHA256SUMS.txt"),
            ),
        )
        val base = ReleaseParser.selectLatestHostRelease(listOf(release), ReleaseParser.PACKAGE_VOICE)
        assertNotNull(base)
        assertEquals("https://dl/AGENTOS_DELTA.json", base!!.agentOsDeltaManifestUrl)
        assertEquals("https://dl/$patchName", base.agentOsDeltaAssetUrls[patchName])

        val sums = ReleaseParser.parseSha256Sums("$patchSha  $patchName\n$toSha  AgentOS.apk\n")
        val enriched = ReleaseParser.enrichCandidate(base, null, sums)
        assertEquals(patchSha, enriched.agentOsDeltaAssetSha256s[patchName])
        assertEquals(toSha, enriched.agentOsApkSha256)
        assertTrue(enriched.agentOsDeltaAssetUrls.containsKey(patchName))
    }
}
