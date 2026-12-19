package com.hexadecinull.vineos.domain

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.compose.runtime.mutableStateListOf
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Entries are explicit saves, independent of one-tap clipboard transfers. */
internal class ClipboardStation(context: Context, private val instanceId: String) {
    private val files = context.applicationContext.filesDir
    private val entries = mutableStateListOf<String>()
    private val names = mutableMapOf<String, String>()
    val items: List<String> get() = entries

    private suspend fun change(write: Boolean = true, operation: suspend () -> Unit): Boolean = gate.withLock {
        try {
            // After a confirmed save/delete starts, commit the matching in-memory
            // change even if the display loses focus during the disk operation.
            if (write) withContext(NonCancellable) { operation() } else operation()
            true
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            false
        }
    }

    suspend fun load() = change(write = false) {
        val stored = withContext(Dispatchers.IO) { StationStorage(files, instanceId).load(key()) }
        names.clear()
        names.putAll(stored)
        entries.clear()
        entries.addAll(stored.keys)
    }

    suspend fun add(text: String) = change {
        if (text !in names) {
            val name = withContext(Dispatchers.IO) { StationStorage(files, instanceId).add(key(), text) }
            names[text] = name
        }
        entries.remove(text)
        entries.add(0, text)
    }

    suspend fun remove(text: String) = change {
        val name = names.getValue(text)
        withContext(Dispatchers.IO) { StationStorage(files, instanceId).remove(name) }
        names.remove(text)
        entries.remove(text)
    }

    suspend fun clear() = change {
        val records = names.values.toList()
        withContext(Dispatchers.IO) {
            val storage = StationStorage(files, instanceId)
            records.forEach(storage::remove)
        }
        names.clear()
        entries.clear()
    }

    private companion object {
        val gate = Mutex()
        const val ALIAS = "wayondroid.clipboard.station.v1"

        fun key(): SecretKey {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
            val spec = KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
                .apply { init(spec) }.generateKey()
        }
    }
}
