package com.hexadecinull.vineos.voice

import com.hexadecinull.vineos.data.models.AgentOsConfigSnapshot
import com.hexadecinull.vineos.data.models.ConversationMode
import com.hexadecinull.vineos.data.models.SpeechBroadcastMode
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentOsConfigSyncTest {
    @Test
    fun parseDefaultsWhenEmptyOrMalformed() {
        val empty = AgentOsConfigSnapshot.parseJson("")
        assertEquals(ConversationMode.FREE_TALK, empty.defaultConversationMode)
        assertFalse(empty.cloudRealtimeVoice)
        assertEquals(SpeechBroadcastMode.OFF, empty.speechBroadcastMode)
        assertFalse(empty.englishUi)
        assertEquals(0L, empty.updatedAtMs)

        val unknown = AgentOsConfigSnapshot.parseJson(
            """{"defaultConversationMode":"bogus","speechMode":42,"updatedAtMs":-10}"""
        )
        assertEquals(ConversationMode.FREE_TALK, unknown.defaultConversationMode)
        assertEquals(SpeechBroadcastMode.ACTIONS_AND_REPLIES, unknown.speechBroadcastMode)
        assertEquals(0L, unknown.updatedAtMs)
    }

    @Test
    fun roundTripJsonSerializationPreservesAllFields() {
        val original = AgentOsConfigSnapshot(
            version = 1,
            defaultConversationMode = ConversationMode.PUSH_TO_TALK,
            cloudRealtimeVoice = true,
            speechBroadcastMode = SpeechBroadcastMode.REPLIES_ONLY,
            englishUi = true,
            updatedAtMs = 1766100123456L,
        )
        val parsed = AgentOsConfigSnapshot.parseJson(original.toJson())
        assertEquals(original, parsed)
    }

    @Test
    fun syncToInstancesRootWritesToAllValidInstancesAndIgnoresOthers() {
        val root = Files.createTempDirectory("wayondroid-cfg-test").toFile()
        try {
            val uuid1 = "11111111-2222-3333-4444-555555555555"
            val uuid2 = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"
            val files1 = File(root, "$uuid1/rootless/data/data/ai.agentos.console/files").apply { mkdirs() }
            val files2 = File(root, "$uuid2/rootless/data/data/ai.agentos.console/files").apply { mkdirs() }
            File(root, "not-a-uuid/rootless/data/data/ai.agentos.console/files").mkdirs()

            val snapshot = AgentOsConfigSnapshot(
                defaultConversationMode = ConversationMode.PUSH_TO_TALK,
                cloudRealtimeVoice = true,
                speechBroadcastMode = SpeechBroadcastMode.ACTIONS_AND_REPLIES,
                englishUi = false,
                updatedAtMs = 999L,
            )

            val synced = AgentOsConfigSync.syncToInstancesRoot(root, snapshot)
            assertEquals(2, synced)

            val cfg1 = File(files1, AgentOsConfigSync.CONFIG_FILE_NAME)
            val cfg2 = File(files2, AgentOsConfigSync.CONFIG_FILE_NAME)
            assertTrue(cfg1.isFile)
            assertTrue(cfg2.isFile)
            assertEquals(snapshot, AgentOsConfigSnapshot.parseJson(cfg1.readText()))
            assertEquals(snapshot, AgentOsConfigSnapshot.parseJson(cfg2.readText()))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun readNewestFromInstancesRootPicksLatestTimestamp() {
        val root = Files.createTempDirectory("wayondroid-cfg-read").toFile()
        try {
            assertNull(AgentOsConfigSync.readNewestFromInstancesRoot(root))

            val files1 = File(root, "11111111-2222-3333-4444-555555555555/rootless/data/data/ai.agentos.console/files").apply { mkdirs() }
            val files2 = File(root, "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee/rootless/data/data/ai.agentos.console/files").apply { mkdirs() }

            val older = AgentOsConfigSnapshot(
                defaultConversationMode = ConversationMode.FREE_TALK,
                updatedAtMs = 1000L,
            )
            val newer = AgentOsConfigSnapshot(
                defaultConversationMode = ConversationMode.PUSH_TO_TALK,
                cloudRealtimeVoice = true,
                updatedAtMs = 2000L,
            )
            File(files1, AgentOsConfigSync.CONFIG_FILE_NAME).writeText(older.toJson())
            File(files2, AgentOsConfigSync.CONFIG_FILE_NAME).writeText(newer.toJson())

            val picked = AgentOsConfigSync.readNewestFromInstancesRoot(root)
            assertNotNull(picked)
            assertEquals(newer, picked)
        } finally {
            root.deleteRecursively()
        }
    }
}
