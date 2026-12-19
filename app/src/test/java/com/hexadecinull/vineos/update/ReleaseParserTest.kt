package com.hexadecinull.vineos.update

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class ReleaseParserTest {
    private val sampleReleasesJson = """
        [
          {
            "tag_name": "p0-draft-999",
            "name": "Draft Build",
            "body": "draft notes",
            "draft": true,
            "prerelease": true,
            "published_at": "2026-12-20T01:00:00Z",
            "html_url": "https://github.com/KarlToon-FFAC/wayondroid-ai/releases/tag/p0-draft-999",
            "assets": [
              {
                "name": "wayondroid-ai-p0-debug.apk",
                "size": 29000000,
                "digest": "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                "browser_download_url": "https://example.com/draft.apk"
              },
              {
                "name": "wayondroid-ai-p0-voice.apk",
                "size": 29000000,
                "digest": "sha256:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                "browser_download_url": "https://example.com/draft-voice.apk"
              }
            ]
          },
          {
            "tag_name": "rom-android13-vanilla-20260927",
            "name": "Android 13 VANILLA ROM",
            "body": "ROM only",
            "draft": false,
            "prerelease": true,
            "published_at": "2026-12-19T10:00:00Z",
            "html_url": "https://github.com/KarlToon-FFAC/wayondroid-ai/releases/tag/rom-android13-vanilla-20260927",
            "assets": [
              {
                "name": "waydroid-android13-vanilla.vrom",
                "size": 800000000,
                "browser_download_url": "https://example.com/rom.vrom"
              }
            ]
          },
          {
            "tag_name": "p0-ba626be7b4c4-50417686119-1",
            "name": "AgentOS P0 debug ba626be7b4c4",
            "body": "older release with voice + debug",
            "draft": false,
            "prerelease": true,
            "published_at": "2026-12-19T00:28:12Z",
            "html_url": "https://github.com/KarlToon-FFAC/wayondroid-ai/releases/tag/p0-ba626be7b4c4-50417686119-1",
            "assets": [
              {
                "name": "wayondroid-ai-p0-voice.apk",
                "size": 28813000,
                "digest": "sha256:1111111111111111111111111111111111111111111111111111111111111111",
                "browser_download_url": "https://example.com/older-voice.apk"
              },
              {
                "name": "wayondroid-ai-p0-debug.apk",
                "size": 28813472,
                "digest": "sha256:6af0f6546e9912f1e8df58dd68f225cb458164e0f428508071ff331903e448d7",
                "browser_download_url": "https://example.com/older.apk"
              }
            ]
          },
          {
            "tag_name": "p0-aac0a5ce2530-50419888311-1",
            "name": "AgentOS P0 0.1.0-p0.7+aac0a5ce2530",
            "body": "newest prerelease (debug only)",
            "draft": false,
            "prerelease": true,
            "published_at": "2026-12-19T00:45:26Z",
            "html_url": "https://github.com/KarlToon-FFAC/wayondroid-ai/releases/tag/p0-aac0a5ce2530-50419888311-1",
            "assets": [
              {
                "name": "AgentOS.apk",
                "size": 46500000,
                "digest": "sha256:f89df89cfa457405c4aaa1ad71824bd96fdebc004d2b2ec43060aa1f24583e0d",
                "browser_download_url": "https://example.com/AgentOS.apk"
              },
              {
                "name": "BUILD_INFO.txt",
                "size": 420,
                "browser_download_url": "https://example.com/BUILD_INFO.txt"
              },
              {
                "name": "SHA256SUMS.txt",
                "size": 190,
                "browser_download_url": "https://example.com/SHA256SUMS.txt"
              },
              {
                "name": "wayondroid-ai-p0-debug.apk",
                "size": 28822884,
                "digest": "sha256:999e2631db51db8d687d368bbc424887290e37ba0dd34635bdc8351f3eb5b493",
                "browser_download_url": "https://example.com/newest.apk"
              }
            ]
          }
        ]
    """.trimIndent()

    @Test
    fun selectLatestHostRelease_skipsDraftAndRomAndPicksNewestDebugPrerelease() {
        val releases = ReleaseParser.parseReleasesJson(sampleReleasesJson)
        val latest = ReleaseParser.selectLatestHostRelease(releases, ReleaseParser.PACKAGE_DEBUG)

        assertThat(latest).isNotNull()
        assertThat(latest!!.tagName).isEqualTo("p0-aac0a5ce2530-50419888311-1")
        assertThat(latest.isPrerelease).isTrue()
        assertThat(latest.hostApkName).isEqualTo("wayondroid-ai-p0-debug.apk")
        assertThat(latest.hostApkUrl).isEqualTo("https://example.com/newest.apk")
        assertThat(latest.hostApkSha256)
            .isEqualTo("999e2631db51db8d687d368bbc424887290e37ba0dd34635bdc8351f3eb5b493")
        assertThat(latest.agentOsApkName).isEqualTo("AgentOS.apk")
        assertThat(latest.agentOsApkUrl).isEqualTo("https://example.com/AgentOS.apk")
        assertThat(latest.commitSha).isEqualTo("aac0a5ce2530")
    }

    @Test
    fun selectLatestHostRelease_forVoiceSkipsDebugOnlyReleasesAndPicksVoiceApk() {
        val releases = ReleaseParser.parseReleasesJson(sampleReleasesJson)
        val latestVoice = ReleaseParser.selectLatestHostRelease(releases, ReleaseParser.PACKAGE_VOICE)

        assertThat(latestVoice).isNotNull()
        assertThat(latestVoice!!.tagName).isEqualTo("p0-ba626be7b4c4-50417686119-1")
        assertThat(latestVoice.hostApkName).isEqualTo("wayondroid-ai-p0-voice.apk")
        assertThat(latestVoice.hostApkUrl).isEqualTo("https://example.com/older-voice.apk")
        assertThat(latestVoice.hostApkSha256)
            .isEqualTo("1111111111111111111111111111111111111111111111111111111111111111")
    }

    @Test
    fun selectLatestHostRelease_forVoiceReturnsNullWhenNoReleaseHasVoiceApk() {
        val debugOnly = ReleaseParser.parseReleasesJson(sampleReleasesJson)
            .filter { it.tagName == "p0-aac0a5ce2530-50419888311-1" }
        assertThat(ReleaseParser.selectLatestHostRelease(debugOnly, ReleaseParser.PACKAGE_VOICE)).isNull()
    }

    @Test
    fun parseBuildInfoAndSha256Sums_enrichesDebugAndVoiceCandidatesSeparately() {
        val buildInfo = ReleaseParser.parseBuildInfo(
            """
            source_commit=aac0a5ce2530db41bf2e911c6859a008082b5f17
            short_commit=aac0a5ce2530
            version_code=10012
            version_name=0.1.0-p0.12+aac0a5ce2530-debug
            signing_cert_sha256=de4ef343d4039fb4038de146e5ce066364ccc52154de200263e8552a80fd4fa7
            voice_version_name=0.1.0-p0.12+aac0a5ce2530-voice
            voice_signing_cert_sha256=36dc7c7db8824008f60b6a9cc423033f30964b223d4bc977a980a0fc37f5aacd
            agentos_version_code=10012
            agentos_version_name=0.1.0-p0.12+aac0a5ce2530
            agentos_vosk_bundled=true
            """.trimIndent(),
        )
        val sums = ReleaseParser.parseSha256Sums(
            """
            2222222222222222222222222222222222222222222222222222222222222222  wayondroid-ai-p0-voice.apk
            999e2631db51db8d687d368bbc424887290e37ba0dd34635bdc8351f3eb5b493  wayondroid-ai-p0-debug.apk
            f89df89cfa457405c4aaa1ad71824bd96fdebc004d2b2ec43060aa1f24583e0d *AgentOS.apk
            """.trimIndent(),
        )

        val baseDebug = ReleaseCandidate(
            tagName = "p0-aac0a5ce2530-50419888311-1",
            title = "AgentOS P0",
            notes = "",
            publishedAt = "2026-12-19T00:45:26Z",
            htmlUrl = "",
            isPrerelease = true,
            hostApkName = "wayondroid-ai-p0-debug.apk",
            hostApkUrl = "https://example.com/newest.apk",
            hostApkSize = 28822884,
            agentOsApkName = "AgentOS.apk",
            agentOsApkUrl = "https://example.com/AgentOS.apk",
            agentOsApkSize = 46500000,
        )
        val enrichedDebug = ReleaseParser.enrichCandidate(baseDebug, buildInfo, sums)

        assertThat(enrichedDebug.versionCode).isEqualTo(10012)
        assertThat(enrichedDebug.versionName).isEqualTo("0.1.0-p0.12+aac0a5ce2530-debug")
        assertThat(enrichedDebug.signingCertSha256)
            .isEqualTo("de4ef343d4039fb4038de146e5ce066364ccc52154de200263e8552a80fd4fa7")
        assertThat(enrichedDebug.commitSha).isEqualTo("aac0a5ce2530")
        assertThat(enrichedDebug.hostApkSha256)
            .isEqualTo("999e2631db51db8d687d368bbc424887290e37ba0dd34635bdc8351f3eb5b493")
        assertThat(enrichedDebug.agentOsApkSha256)
            .isEqualTo("f89df89cfa457405c4aaa1ad71824bd96fdebc004d2b2ec43060aa1f24583e0d")
        assertThat(enrichedDebug.agentOsVoskBundled).isTrue()

        val baseVoice = baseDebug.copy(
            hostApkName = "wayondroid-ai-p0-voice.apk",
            hostApkUrl = "https://example.com/newest-voice.apk",
        )
        val enrichedVoice = ReleaseParser.enrichCandidate(baseVoice, buildInfo, sums)

        assertThat(enrichedVoice.versionCode).isEqualTo(10012)
        assertThat(enrichedVoice.versionName).isEqualTo("0.1.0-p0.12+aac0a5ce2530-voice")
        assertThat(enrichedVoice.signingCertSha256)
            .isEqualTo("36dc7c7db8824008f60b6a9cc423033f30964b223d4bc977a980a0fc37f5aacd")
        assertThat(enrichedVoice.hostApkSha256)
            .isEqualTo("2222222222222222222222222222222222222222222222222222222222222222")
        assertThat(enrichedVoice.agentOsApkSha256)
            .isEqualTo("f89df89cfa457405c4aaa1ad71824bd96fdebc004d2b2ec43060aa1f24583e0d")
    }

    @Test
    fun compareVersions_handlesVersionCodeAndLegacyFallback() {
        val v10008 = ReleaseCandidate(
            tagName = "p0-bbbbbbbbbbbb-1-1",
            title = "v10008",
            notes = "",
            publishedAt = "",
            htmlUrl = "",
            isPrerelease = true,
            hostApkName = "wayondroid-ai-p0-debug.apk",
            hostApkUrl = "",
            hostApkSize = 0L,
            versionCode = 10008,
            commitSha = "bbbbbbbbbbbb",
        )
        assertThat(ReleaseParser.compareVersions(10007, "aaaaaaaaaaaa", v10008))
            .isEqualTo(UpdateAvailability.UPDATE_AVAILABLE)
        assertThat(ReleaseParser.compareVersions(10008, "bbbbbbbbbbbb", v10008))
            .isEqualTo(UpdateAvailability.UP_TO_DATE)
        assertThat(ReleaseParser.compareVersions(10009, "cccccccccccc", v10008))
            .isEqualTo(UpdateAvailability.UP_TO_DATE)

        val legacyWithoutVersionCode = v10008.copy(versionCode = null)
        assertThat(ReleaseParser.compareVersions(10007, "aaaaaaaaaaaa", legacyWithoutVersionCode))
            .isEqualTo(UpdateAvailability.UP_TO_DATE)
        assertThat(ReleaseParser.compareVersions(1, "aaaaaaaaaaaa", legacyWithoutVersionCode))
            .isEqualTo(UpdateAvailability.UPDATE_AVAILABLE)
    }

    @Test
    fun verifySha256_normalizesAndDetectsMismatch() {
        val expected = "sha256:DE4EF343D4039FB4038DE146E5CE066364CCC52154DE200263E8552A80FD4FA7"
        val actual = "de4ef343d4039fb4038de146e5ce066364ccc52154de200263e8552a80fd4fa7"
        assertThat(ReleaseParser.verifySha256(actual, expected)).isTrue()
        assertThat(ReleaseParser.verifySha256("0".repeat(64), expected)).isFalse()
    }

    @Test
    fun checkSignatureCompatibility_detectsMatchAndMismatch() {
        val certA = "de4ef343d4039fb4038de146e5ce066364ccc52154de200263e8552a80fd4fa7"
        val certB = "1111111111111111111111111111111111111111111111111111111111111111"

        val ok = ReleaseParser.checkSignatureCompatibility(
            installedPackageName = "com.hexadecinull.vineos.debug",
            installedCertSha256Set = setOf(certA),
            apkPackageName = "com.hexadecinull.vineos.debug",
            apkCertSha256Set = setOf(certA),
        )
        assertThat(ok).isEqualTo(SignatureCheckResult.Compatible("com.hexadecinull.vineos.debug", certA))

        val mismatch = ReleaseParser.checkSignatureCompatibility(
            installedPackageName = "com.hexadecinull.vineos.debug",
            installedCertSha256Set = setOf(certB),
            apkPackageName = "com.hexadecinull.vineos.debug",
            apkCertSha256Set = setOf(certA),
        )
        assertThat(mismatch).isEqualTo(
            SignatureCheckResult.SignatureMismatch(
                packageName = "com.hexadecinull.vineos.debug",
                installedCertSha256 = certB,
                apkCertSha256 = certA,
            ),
        )

        val pkgMismatch = ReleaseParser.checkSignatureCompatibility(
            installedPackageName = "com.hexadecinull.vineos.debug",
            installedCertSha256Set = setOf(certA),
            apkPackageName = "com.hexadecinull.vineos",
            apkCertSha256Set = setOf(certA),
        )
        assertThat(pkgMismatch).isInstanceOf(SignatureCheckResult.PackageNameMismatch::class.java)
    }
}
