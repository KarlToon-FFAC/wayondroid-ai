package com.hexadecinull.vineos.update

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class AgentOsSyncPlannerTest {
    @Test
    fun parseDumpsysPackage_extractsVersionAndVoskBundle() {
        val output = """
            Packages:
              Package [ai.agentos.console] (12345):
                versionCode=10007 minSdk=26 targetSdk=33
                versionName=0.1.0-p0.7+aac0a5ce2530
        """.trimIndent()
        val info = AgentOsSyncPlanner.parseDumpsysPackage(
            dumpsysOutput = output,
            apkPath = "/data/app/~~abc/ai.agentos.console-1/base.apk",
            apkSizeBytes = 46_500_000L,
        )
        assertThat(info.installed).isTrue()
        assertThat(info.versionCode).isEqualTo(10007)
        assertThat(info.versionName).isEqualTo("0.1.0-p0.7+aac0a5ce2530")
        assertThat(info.hasVoskBundle).isTrue()
    }

    @Test
    fun hasVoskZipEntries_requiresModelAndNativeLibs() {
        assertThat(
            AgentOsSyncPlanner.hasVoskZipEntries(
                listOf(
                    "AndroidManifest.xml",
                    "classes.dex",
                    "assets/voice-model.zip",
                    "lib/arm64-v8a/libvosk.so",
                    "lib/arm64-v8a/libmandarin.so",
                ),
            ),
        ).isTrue()

        assertThat(
            AgentOsSyncPlanner.hasVoskZipEntries(
                listOf("AndroidManifest.xml", "classes.dex", "resources.arsc"),
            ),
        ).isFalse()
    }

    @Test
    fun decide_blocksSlimApkOverwritingInstalledVoskApkByDefault() {
        val installedFull = GuestAgentOsInfo(
            installed = true,
            versionCode = 1,
            apkSizeBytes = 46_500_000L,
            hasVoskBundle = true,
        )
        val slimCandidate = CandidateAgentOsInfo(
            versionCode = 10007,
            apkSizeBytes = 136_000L,
            hasVoskBundle = false,
        )

        val blocked = AgentOsSyncPlanner.decide(installedFull, slimCandidate, allowSlimDowngrade = false)
        assertThat(blocked).isInstanceOf(AgentOsSyncDecision.BlockedWouldLoseVosk::class.java)

        val forced = AgentOsSyncPlanner.decide(installedFull, slimCandidate, allowSlimDowngrade = true)
        assertThat(forced).isInstanceOf(AgentOsSyncDecision.ProceedInstall::class.java)
    }

    @Test
    fun decide_allowsFullVoskUpgradeAndSkipsUpToDate() {
        val installedFull = GuestAgentOsInfo(
            installed = true,
            versionCode = 10007,
            apkSizeBytes = 46_500_000L,
            hasVoskBundle = true,
        )
        val newerFull = CandidateAgentOsInfo(
            versionCode = 10008,
            apkSizeBytes = 46_800_000L,
            hasVoskBundle = true,
        )
        val sameFull = newerFull.copy(versionCode = 10007)

        assertThat(AgentOsSyncPlanner.decide(installedFull, newerFull))
            .isInstanceOf(AgentOsSyncDecision.ProceedInstall::class.java)
        assertThat(AgentOsSyncPlanner.decide(installedFull, sameFull))
            .isInstanceOf(AgentOsSyncDecision.AlreadyUpToDate::class.java)
    }
}
