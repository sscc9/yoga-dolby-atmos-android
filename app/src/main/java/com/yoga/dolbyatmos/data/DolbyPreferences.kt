package com.yoga.dolbyatmos.data

import android.content.Context
import android.content.SharedPreferences
import com.yoga.dolbyatmos.audio.RootEngineStatus
import com.yoga.dolbyatmos.model.DolbyUiState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

object DolbyRepository {

    private const val PREFS_NAME = "ios_coreaudio_prefs_v3_pure"
    private var prefs: SharedPreferences? = null

    private val _state = MutableStateFlow(DolbyUiState())
    val state: StateFlow<DolbyUiState> = _state.asStateFlow()

    private val broadcastSessions = ConcurrentHashMap<Int, String>()
    private val dumpDetectedSessions = ConcurrentHashMap<Int, String>()
    private val _activeSessions = MutableStateFlow<Map<Int, String>>(emptyMap())
    val activeSessions: StateFlow<Map<Int, String>> = _activeSessions.asStateFlow()

    @Synchronized
    fun init(context: Context) {
        if (prefs != null) return
        val sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs = sp

        _state.value = DolbyUiState(
            masterEnabled = sp.getBoolean("master_enabled", true),
            bypassOnHeadphone = sp.getBoolean("bypass_on_headphone_v31", true),
            excludeFromRecents = sp.getBoolean("exclude_from_recents", true),
            globalMixFallback = sp.getBoolean("global_mix_fallback", true)
        )
    }

    private fun rebuildMergedSessions() {
        val merged = LinkedHashMap<Int, String>()
        merged.putAll(broadcastSessions)
        merged.putAll(dumpDetectedSessions)
        _activeSessions.value = merged
        _state.update { it.copy(activeSessionCount = merged.size) }
    }

    fun registerAudioSession(sessionId: Int, packageName: String) {
        if (sessionId <= 0) return
        if (packageName.startsWith("dev.idroid")) return
        broadcastSessions[sessionId] = packageName.ifBlank { "播放器" }
        rebuildMergedSessions()
    }

    fun unregisterAudioSession(sessionId: Int) {
        if (sessionId <= 0) return
        broadcastSessions.remove(sessionId)
        rebuildMergedSessions()
    }

    fun updateDumpDetectedSessions(sessions: Map<Int, String>): Boolean {
        if (dumpDetectedSessions == sessions) return false
        dumpDetectedSessions.clear()
        dumpDetectedSessions.putAll(sessions)
        rebuildMergedSessions()
        return true
    }

    fun updateRuntimeHardwareStatus(
        detectedHeadphone: Boolean,
        deviceName: String,
        globalMixAttached: Boolean,
        sessionCount: Int,
        sessionSummary: String,
        enhancedDumpEnabled: Boolean = _state.value.enhancedDumpEnabled
    ) {
        _state.update { prev ->
            prev.copy(
                detectedHeadphone = detectedHeadphone,
                connectedDeviceName = deviceName,
                globalMixAttached = globalMixAttached,
                activeSessionCount = sessionCount,
                attachedSessionSummary = sessionSummary,
                enhancedDumpEnabled = enhancedDumpEnabled
            )
        }
    }

    fun updateRootEngineStatus(status: RootEngineStatus) {
        _state.update { prev ->
            prev.copy(
                rootNativeActive = status.isRootNativeActive,
                rootShellGranted = status.rootShellGranted,
                detectedRootManagerPkg = status.detectedRootManagerPkg,
                detectedRootManagerName = status.detectedRootManagerName
            )
        }
    }

    fun setMasterEnabled(enabled: Boolean) {
        prefs?.edit()?.putBoolean("master_enabled", enabled)?.apply()
        _state.update { it.copy(masterEnabled = enabled) }
    }

    fun setBypassOnHeadphone(bypass: Boolean) {
        prefs?.edit()?.putBoolean("bypass_on_headphone_v31", bypass)?.apply()
        _state.update { it.copy(bypassOnHeadphone = bypass) }
    }

    fun updateMediaVolumeRatio(ratio: Float) {
        val clamped = ratio.coerceIn(0.02f, 1.0f)
        _state.update { prev ->
            if (abs(prev.mediaVolumeRatio - clamped) < 0.002f) {
                prev
            } else {
                prev.copy(mediaVolumeRatio = clamped)
            }
        }
    }

    fun setExcludeFromRecents(exclude: Boolean) {
        prefs?.edit()?.putBoolean("exclude_from_recents", exclude)?.apply()
        _state.update { it.copy(excludeFromRecents = exclude) }
    }

    fun hasAskedNotificationPermission(): Boolean {
        return prefs?.getBoolean("asked_notification_perm", false) ?: false
    }

    fun markNotificationPermissionAsked() {
        prefs?.edit()?.putBoolean("asked_notification_perm", true)?.apply()
    }

    fun setGlobalMixFallback(enabled: Boolean) {
        prefs?.edit()?.putBoolean("global_mix_fallback", enabled)?.apply()
        _state.update { it.copy(globalMixFallback = enabled) }
    }
}
