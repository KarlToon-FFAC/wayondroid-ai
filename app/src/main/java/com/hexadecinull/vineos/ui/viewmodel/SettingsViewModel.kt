package com.hexadecinull.vineos.ui.viewmodel

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.hexadecinull.vineos.data.models.AgentOsConfigSnapshot
import com.hexadecinull.vineos.data.repository.AppPreferences
import com.hexadecinull.vineos.ui.screens.AppSettings
import com.hexadecinull.vineos.voice.AgentOsConfigSync
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val prefs: AppPreferences,
    @ApplicationContext private val context: Context,
) : ViewModel() {
    // No grace period on settings: sources are already-cached hot flows, so a rebuild on resubscribe is cheap
    val settings: StateFlow<AppSettings> = combine(
        prefs.dynamicColor,
        prefs.keepScreenOn,
        prefs.defaultRamMb,
        prefs.defaultStorageMb,
        prefs.showTechInfo,
    ) { dynamicColor, keepScreenOn, ramMb, storageMb, techInfo ->
        AppSettings(
            dynamicColor = dynamicColor,
            keepScreenOn = keepScreenOn,
            defaultRamMb = ramMb,
            defaultStorageMb = storageMb,
            showTechnicalInfo = techInfo,
        )
    }.combine(prefs.allowRootInstances) { partial, allowRoot ->
        partial.copy(allowRootInstances = allowRoot)
    }.combine(prefs.defaultCpuCores) { partial, cpuCores ->
        partial.copy(defaultCpuCores = cpuCores)
    }.combine(prefs.navButtons) { partial, value ->
        partial.copy(navButtons = value)
    }.combine(prefs.screenFit) { partial, value ->
        partial.copy(screenFit = value)
    }.combine(prefs.guestResolution) { partial, value ->
        partial.copy(guestResolution = value)
    }.combine(prefs.avoidCutout) { partial, value ->
        partial.copy(avoidCutout = value)
    }.combine(prefs.guestNetwork) { partial, value ->
        partial.copy(guestNetwork = value)
    }.combine(prefs.gpuAcceleration) { partial, value ->
        partial.copy(gpuAcceleration = value)
    }.combine(prefs.defaultConversationMode) { partial, value ->
        partial.copy(defaultConversationMode = value)
    }.combine(prefs.cloudRealtimeVoice) { partial, value ->
        partial.copy(cloudRealtimeVoice = value)
    }.combine(prefs.speechBroadcastMode) { partial, value ->
        partial.copy(speechBroadcastMode = value)
    }.combine(prefs.agentOsEnglishUi) { partial, value ->
        partial.copy(agentOsEnglishUi = value)
    }.combine(prefs.dualVolumeVoiceShortcut) { partial, value ->
        partial.copy(dualVolumeVoiceShortcut = value)
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(),
        initialValue = AppSettings(),
    )

    init {
        reconcileAgentOsConfig()
    }

    /**
     * Reconciles unified AgentOS settings between host DataStore and embedded guest config files.
     * If the user modified settings inside Guest AgentOS more recently, adopts them; otherwise
     * mirrors host settings to all existing instances so guest picks them up live.
     */
    fun reconcileAgentOsConfig() {
        viewModelScope.launch {
            val hostUpdatedAt = prefs.agentOsConfigUpdatedAtMs.first()
            val guestSnapshot = withContext(Dispatchers.IO) {
                AgentOsConfigSync.readNewestFromContext(context)
            }
            if (guestSnapshot != null && guestSnapshot.updatedAtMs > hostUpdatedAt) {
                prefs.setDefaultConversationMode(guestSnapshot.defaultConversationMode)
                prefs.setCloudRealtimeVoice(guestSnapshot.cloudRealtimeVoice)
                prefs.setSpeechBroadcastMode(guestSnapshot.speechBroadcastMode)
                prefs.setAgentOsEnglishUi(guestSnapshot.englishUi)
                prefs.setAgentOsConfigUpdatedAtMs(guestSnapshot.updatedAtMs)
                withContext(Dispatchers.IO) {
                    AgentOsConfigSync.syncFromContext(context, guestSnapshot)
                }
            } else {
                val snapshot = AgentOsConfigSnapshot(
                    defaultConversationMode = prefs.defaultConversationMode.first(),
                    cloudRealtimeVoice = prefs.cloudRealtimeVoice.first(),
                    speechBroadcastMode = prefs.speechBroadcastMode.first(),
                    englishUi = prefs.agentOsEnglishUi.first(),
                    updatedAtMs = hostUpdatedAt,
                )
                withContext(Dispatchers.IO) {
                    AgentOsConfigSync.syncFromContext(context, snapshot)
                }
            }
        }
    }

    fun update(newSettings: AppSettings) {
        val current = settings.value
        viewModelScope.launch {
            if (newSettings.dynamicColor != current.dynamicColor) prefs.setDynamicColor(newSettings.dynamicColor)
            if (newSettings.keepScreenOn != current.keepScreenOn) prefs.setKeepScreenOn(newSettings.keepScreenOn)
            if (newSettings.defaultRamMb != current.defaultRamMb) prefs.setDefaultRamMb(newSettings.defaultRamMb)
            if (newSettings.defaultStorageMb != current.defaultStorageMb) prefs.setDefaultStorageMb(newSettings.defaultStorageMb)
            if (newSettings.defaultCpuCores != current.defaultCpuCores) prefs.setDefaultCpuCores(newSettings.defaultCpuCores)
            if (newSettings.showTechnicalInfo != current.showTechnicalInfo) prefs.setShowTechInfo(newSettings.showTechnicalInfo)
            if (newSettings.allowRootInstances != current.allowRootInstances) prefs.setAllowRootInstances(newSettings.allowRootInstances)
            if (newSettings.navButtons != current.navButtons) prefs.setNavButtons(newSettings.navButtons)
            if (newSettings.screenFit != current.screenFit) prefs.setScreenFit(newSettings.screenFit)
            if (newSettings.guestResolution != current.guestResolution) prefs.setGuestResolution(newSettings.guestResolution)
            if (newSettings.avoidCutout != current.avoidCutout) prefs.setAvoidCutout(newSettings.avoidCutout)
            if (newSettings.guestNetwork != current.guestNetwork) prefs.setGuestNetwork(newSettings.guestNetwork)
            if (newSettings.gpuAcceleration != current.gpuAcceleration) prefs.setGpuAcceleration(newSettings.gpuAcceleration)
            if (newSettings.dualVolumeVoiceShortcut != current.dualVolumeVoiceShortcut) {
                prefs.setDualVolumeVoiceShortcut(newSettings.dualVolumeVoiceShortcut)
            }

            val agentOsChanged =
                newSettings.defaultConversationMode != current.defaultConversationMode ||
                    newSettings.cloudRealtimeVoice != current.cloudRealtimeVoice ||
                    newSettings.speechBroadcastMode != current.speechBroadcastMode ||
                    newSettings.agentOsEnglishUi != current.agentOsEnglishUi

            if (agentOsChanged) {
                val now = System.currentTimeMillis()
                prefs.setDefaultConversationMode(newSettings.defaultConversationMode)
                prefs.setCloudRealtimeVoice(newSettings.cloudRealtimeVoice)
                prefs.setSpeechBroadcastMode(newSettings.speechBroadcastMode)
                prefs.setAgentOsEnglishUi(newSettings.agentOsEnglishUi)
                prefs.setAgentOsConfigUpdatedAtMs(now)
                val snapshot = AgentOsConfigSnapshot(
                    defaultConversationMode = newSettings.defaultConversationMode,
                    cloudRealtimeVoice = newSettings.cloudRealtimeVoice,
                    speechBroadcastMode = newSettings.speechBroadcastMode,
                    englishUi = newSettings.agentOsEnglishUi,
                    updatedAtMs = now,
                )
                withContext(Dispatchers.IO) {
                    AgentOsConfigSync.syncFromContext(context, snapshot)
                }
            }
        }
    }
}
