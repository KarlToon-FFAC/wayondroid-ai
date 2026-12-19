package com.hexadecinull.vineos.data.repository

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.hexadecinull.vineos.data.models.ConversationMode
import com.hexadecinull.vineos.data.models.GuestResolution
import com.hexadecinull.vineos.data.models.NavButtonsMode
import com.hexadecinull.vineos.data.models.ScreenFit
import com.hexadecinull.vineos.data.models.SpeechBroadcastMode
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "vineos_prefs")

@Singleton
class AppPreferences @Inject constructor(@ApplicationContext private val context: Context) {
    private val store = context.dataStore

    private object Keys {
        val DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
        val KEEP_SCREEN_ON = booleanPreferencesKey("keep_screen_on")
        val DEFAULT_RAM_MB = intPreferencesKey("default_ram_mb")
        val DEFAULT_STORAGE_MB = intPreferencesKey("default_storage_mb")
        val DEFAULT_CPU_CORES = intPreferencesKey("default_cpu_cores")
        val SHOW_TECH_INFO = booleanPreferencesKey("show_tech_info")
        val ALLOW_ROOT = booleanPreferencesKey("allow_root_instances")
        val NAV_BUTTONS = stringPreferencesKey("nav_buttons_mode")
        val SCREEN_FIT = stringPreferencesKey("screen_fit")
        val GUEST_RESOLUTION = stringPreferencesKey("guest_resolution")
        val AVOID_CUTOUT = booleanPreferencesKey("avoid_cutout")
        val GUEST_NETWORK = booleanPreferencesKey("guest_network")
        val GPU_ACCELERATION = booleanPreferencesKey("gpu_acceleration")
        val DEFAULT_CONVERSATION_MODE = stringPreferencesKey("default_conversation_mode")
        val CLOUD_REALTIME_VOICE = booleanPreferencesKey("cloud_realtime_voice")
        val SPEECH_BROADCAST_MODE = intPreferencesKey("speech_broadcast_mode")
        val AGENTOS_ENGLISH_UI = booleanPreferencesKey("agentos_english_ui")
        val AGENTOS_CONFIG_UPDATED_AT = longPreferencesKey("agentos_config_updated_at")
        val DUAL_VOLUME_VOICE_SHORTCUT = booleanPreferencesKey("dual_volume_voice_shortcut")
    }

    companion object {
        const val DEFAULT_RAM_MB = 1024
        const val DEFAULT_STORAGE_MB = 4096
        const val DEFAULT_CPU_CORES = 0
    }

    val dynamicColor: Flow<Boolean> = store.data
        .catchIO()
        .map { it[Keys.DYNAMIC_COLOR] ?: true }

    val keepScreenOn: Flow<Boolean> = store.data
        .catchIO()
        .map { it[Keys.KEEP_SCREEN_ON] ?: true }

    val defaultRamMb: Flow<Int> = store.data
        .catchIO()
        .map { it[Keys.DEFAULT_RAM_MB] ?: DEFAULT_RAM_MB }

    val defaultStorageMb: Flow<Int> = store.data
        .catchIO()
        .map { it[Keys.DEFAULT_STORAGE_MB] ?: DEFAULT_STORAGE_MB }

    val defaultCpuCores: Flow<Int> = store.data
        .catchIO()
        .map { it[Keys.DEFAULT_CPU_CORES] ?: DEFAULT_CPU_CORES }

    val showTechInfo: Flow<Boolean> = store.data
        .catchIO()
        .map { it[Keys.SHOW_TECH_INFO] ?: false }

    val allowRootInstances: Flow<Boolean> = store.data
        .catchIO()
        .map { it[Keys.ALLOW_ROOT] ?: false }

    val navButtons: Flow<NavButtonsMode> = store.data
        .catchIO()
        .map { NavButtonsMode.fromName(it[Keys.NAV_BUTTONS]) }

    val screenFit: Flow<ScreenFit> = store.data
        .catchIO()
        .map { ScreenFit.fromName(it[Keys.SCREEN_FIT]) }

    val guestResolution: Flow<GuestResolution> = store.data
        .catchIO()
        .map { GuestResolution.fromName(it[Keys.GUEST_RESOLUTION]) }

    val avoidCutout: Flow<Boolean> = store.data
        .catchIO()
        .map { it[Keys.AVOID_CUTOUT] ?: false }

    val guestNetwork: Flow<Boolean> = store.data
        .catchIO()
        .map { it[Keys.GUEST_NETWORK] ?: true }

    val gpuAcceleration: Flow<Boolean> = store.data
        .catchIO()
        .map { it[Keys.GPU_ACCELERATION] ?: false }

    val defaultConversationMode: Flow<ConversationMode> = store.data
        .catchIO()
        .map { ConversationMode.fromWire(it[Keys.DEFAULT_CONVERSATION_MODE]) }

    val cloudRealtimeVoice: Flow<Boolean> = store.data
        .catchIO()
        .map { it[Keys.CLOUD_REALTIME_VOICE] ?: false }

    val speechBroadcastMode: Flow<SpeechBroadcastMode> = store.data
        .catchIO()
        .map { SpeechBroadcastMode.fromCode(it[Keys.SPEECH_BROADCAST_MODE] ?: SpeechBroadcastMode.OFF.code) }

    val agentOsEnglishUi: Flow<Boolean> = store.data
        .catchIO()
        .map { it[Keys.AGENTOS_ENGLISH_UI] ?: false }

    val agentOsConfigUpdatedAtMs: Flow<Long> = store.data
        .catchIO()
        .map { it[Keys.AGENTOS_CONFIG_UPDATED_AT] ?: 0L }

    val dualVolumeVoiceShortcut: Flow<Boolean> = store.data
        .catchIO()
        .map { it[Keys.DUAL_VOLUME_VOICE_SHORTCUT] ?: true }

    suspend fun setDynamicColor(value: Boolean) = store.edit { it[Keys.DYNAMIC_COLOR] = value }

    suspend fun setKeepScreenOn(value: Boolean) = store.edit { it[Keys.KEEP_SCREEN_ON] = value }

    suspend fun setDefaultRamMb(value: Int) = store.edit { it[Keys.DEFAULT_RAM_MB] = value }

    suspend fun setDefaultStorageMb(value: Int) = store.edit { it[Keys.DEFAULT_STORAGE_MB] = value }

    suspend fun setDefaultCpuCores(value: Int) = store.edit { it[Keys.DEFAULT_CPU_CORES] = value }

    suspend fun setShowTechInfo(value: Boolean) = store.edit { it[Keys.SHOW_TECH_INFO] = value }

    suspend fun setAllowRootInstances(value: Boolean) = store.edit { it[Keys.ALLOW_ROOT] = value }

    suspend fun setNavButtons(value: NavButtonsMode) = store.edit { it[Keys.NAV_BUTTONS] = value.name }

    suspend fun setScreenFit(value: ScreenFit) = store.edit { it[Keys.SCREEN_FIT] = value.name }

    suspend fun setGuestResolution(value: GuestResolution) = store.edit { it[Keys.GUEST_RESOLUTION] = value.name }

    suspend fun setAvoidCutout(value: Boolean) = store.edit { it[Keys.AVOID_CUTOUT] = value }

    suspend fun setGuestNetwork(value: Boolean) = store.edit { it[Keys.GUEST_NETWORK] = value }

    suspend fun setGpuAcceleration(value: Boolean) = store.edit { it[Keys.GPU_ACCELERATION] = value }

    suspend fun setDefaultConversationMode(value: ConversationMode) = store.edit {
        it[Keys.DEFAULT_CONVERSATION_MODE] = value.wire
    }

    suspend fun setCloudRealtimeVoice(value: Boolean) = store.edit { it[Keys.CLOUD_REALTIME_VOICE] = value }

    suspend fun setSpeechBroadcastMode(value: SpeechBroadcastMode) = store.edit {
        it[Keys.SPEECH_BROADCAST_MODE] = value.code
    }

    suspend fun setAgentOsEnglishUi(value: Boolean) = store.edit { it[Keys.AGENTOS_ENGLISH_UI] = value }

    suspend fun setAgentOsConfigUpdatedAtMs(value: Long) = store.edit { it[Keys.AGENTOS_CONFIG_UPDATED_AT] = value }

    suspend fun setDualVolumeVoiceShortcut(value: Boolean) = store.edit { it[Keys.DUAL_VOLUME_VOICE_SHORTCUT] = value }

    private fun Flow<Preferences>.catchIO() = catch { e -> if (e is IOException) emit(emptyPreferences()) else throw e }
}
