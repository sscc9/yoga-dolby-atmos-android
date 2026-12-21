package com.yoga.dolbyatmos.audio

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.audiofx.DynamicsProcessing
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.os.HandlerCompat
import com.yoga.dolbyatmos.data.DolbyRepository
import com.yoga.dolbyatmos.model.DolbyUiState
import com.yoga.dolbyatmos.model.IosCoreAudioTuningData
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class DolbyDspEngine(context: Context) {

    companion object {
        private const val TAG = "IosCoreAudioDSP"
        private const val GLOBAL_SESSION_ID = 0
        private const val EFFECT_PRIORITY = 1000
        private const val ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
        private const val EXTRA_VOLUME_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"
        private const val SAFE_MUTE_ATTACH_GAIN_DB = -65.0f
        private val HANDSHAKE_TOKEN = Any()

        private val PIID_REGEX = Regex("""\bpiid:(\d+)""")
        private val UID_REGEX = Regex("""\bu/pid:(\d+)/\d+""")
        private val STATE_REGEX = Regex("""\bstate:([A-Za-z_]+)""")
        private val USAGE_REGEX = Regex("""\busage=([A-Za-z0-9_]+)""")
        private val SESSION_REGEX = Regex("""\bsessionId:(\d+)""")
        private val MEDIA_USAGES = setOf("USAGE_MEDIA", "USAGE_GAME", "USAGE_UNKNOWN")
    }

    private data class ParsedPlaybackTrack(
        val piid: Int,
        val uid: Int,
        val sessionId: Int,
        val state: String,
        val packageName: String
    )

    private class SessionEffects(
        val sessionId: Int,
        val dp: DynamicsProcessing,
        @Volatile var warmingUp: Boolean = false
    )

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private val sessionEffectsMap = ConcurrentHashMap<Int, SessionEffects>()

    /**
     * Tracks sessions that have already been observed in `state:started` and completed at least one
     * live active-thread volume handshake. We NEVER pre-attach to a `state:paused` session before it
     * starts playing, because Android 17 `AudioFlinger` skips `EffectChain::setVolume_l` on standby chains!
     */
    private val syncedActiveSessions: MutableSet<Int> = Collections.newSetFromMap(ConcurrentHashMap())

    @Volatile
    private var detectedHeadphone: Boolean = false

    @Volatile
    private var connectedDeviceName: String = "手机内置扬声器"

    @Volatile
    private var idroidPlayingActive: Boolean = false

    @Volatile
    private var startedSessionIds: Set<Int> = emptySet()

    @Volatile
    private var pendingResyncOnNextStart: Boolean = false

    @Volatile
    private var handshakeRestoreVol: Int = -1

    @Volatile
    private var suppressVolumeCallback: Boolean = false

    private val uidPackageCache = ConcurrentHashMap<Int, String>()
    private val scanExecutor = Executors.newSingleThreadScheduledExecutor()
    private var followUpScanFuture: ScheduledFuture<*>? = null

    private var lastAppliedDspState: DolbyUiState? = null

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            triggerPlaybackSessionScan(withFollowUp = true)
        }
    }

    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (suppressVolumeCallback) return
            if (intent?.action != ACTION_VOLUME_CHANGED) return
            val streamType = intent.getIntExtra(EXTRA_VOLUME_STREAM_TYPE, -1)
            if (streamType == -1 || streamType == AudioManager.STREAM_MUSIC) {
                if (startedSessionIds.isEmpty() && sessionEffectsMap.keys.any { it != GLOBAL_SESSION_ID }) {
                    pendingResyncOnNextStart = true
                }
                syncCurrentMediaVolume()
            }
        }
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            refreshOutputDeviceAndReapply()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            refreshOutputDeviceAndReapply()
        }
    }

    fun start() {
        refreshOutputDeviceStateOnly()
        syncCurrentMediaVolume()
        publishRuntimeStatus()
        audioManager.registerAudioDeviceCallback(deviceCallback, mainHandler)
        audioManager.registerAudioPlaybackCallback(playbackCallback, mainHandler)
        try {
            ContextCompat.registerReceiver(
                appContext,
                volumeReceiver,
                IntentFilter(ACTION_VOLUME_CHANGED),
                ContextCompat.RECEIVER_EXPORTED
            )
        } catch (_: Throwable) {
        }
        applyState(DolbyRepository.state.value)
        triggerPlaybackSessionScan(withFollowUp = true)
    }

    fun stop() {
        mainHandler.removeCallbacksAndMessages(null)
        val restoreVol = handshakeRestoreVol
        if (restoreVol >= 0) {
            handshakeRestoreVol = -1
            try {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, restoreVol, 0)
            } catch (_: Throwable) {
            }
        }
        try {
            audioManager.unregisterAudioDeviceCallback(deviceCallback)
        } catch (_: Exception) {
        }
        try {
            audioManager.unregisterAudioPlaybackCallback(playbackCallback)
        } catch (_: Throwable) {
        }
        try {
            appContext.unregisterReceiver(volumeReceiver)
        } catch (_: Throwable) {
        }
        try {
            followUpScanFuture?.cancel(false)
            scanExecutor.shutdownNow()
        } catch (_: Throwable) {
        }
        releaseAllSessions()
    }

    private fun hasDumpPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.DUMP
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun resolvePackageForUid(uid: Int): String {
        uidPackageCache[uid]?.let { return it }
        val resolved = try {
            appContext.packageManager.getPackagesForUid(uid)?.firstOrNull().orEmpty()
        } catch (_: Throwable) {
            ""
        }
        if (resolved.isNotEmpty()) {
            uidPackageCache[uid] = resolved
        }
        return resolved
    }

    private fun triggerPlaybackSessionScan(withFollowUp: Boolean) {
        if (!hasDumpPermission()) return
        try {
            scanExecutor.execute { scanActiveSessionsViaDump() }
            if (withFollowUp) {
                followUpScanFuture?.cancel(false)
                followUpScanFuture = scanExecutor.schedule(
                    { scanActiveSessionsViaDump() },
                    260L,
                    TimeUnit.MILLISECONDS
                )
            }
        } catch (_: Throwable) {
        }
    }

    private fun scanActiveSessionsViaDump() {
        if (!hasDumpPermission()) return

        val configLines = ArrayList<String>(24)
        try {
            val proc = ProcessBuilder("/system/bin/dumpsys", "audio")
                .redirectErrorStream(true)
                .start()
            try {
                proc.inputStream.bufferedReader().useLines { seq ->
                    seq.forEach { line ->
                        if (line.contains("AudioPlaybackConfiguration ")) {
                            configLines.add(line)
                        }
                    }
                }
                proc.waitFor(1500L, TimeUnit.MILLISECONDS)
            } finally {
                try {
                    proc.destroy()
                } catch (_: Throwable) {
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "AudioService dumpsys scan skipped: ${e.message}")
            return
        }

        var foundIdroidStarted = false
        val startedTracks = ArrayList<ParsedPlaybackTrack>()
        val pausedTracks = ArrayList<ParsedPlaybackTrack>()

        for (line in configLines) {
            val state = STATE_REGEX.find(line)?.groupValues?.getOrNull(1).orEmpty()
            if (state != "started" && state != "paused") continue

            val sessionId = SESSION_REGEX.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
            if (sessionId <= 0) continue

            val uid = UID_REGEX.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
            if (uid < 10000) continue

            val usage = USAGE_REGEX.find(line)?.groupValues?.getOrNull(1).orEmpty()
            if (usage.isNotEmpty() && usage !in MEDIA_USAGES) continue

            val pkg = resolvePackageForUid(uid)
            if (pkg == "com.android.systemui" || pkg.startsWith("com.yoga.dolbyatmos")) continue

            if (pkg.startsWith("dev.idroid")) {
                if (state == "started") {
                    foundIdroidStarted = true
                }
                continue
            }

            val piid = PIID_REGEX.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
            val track = ParsedPlaybackTrack(
                piid = piid,
                uid = uid,
                sessionId = sessionId,
                state = state,
                packageName = pkg.ifBlank { "播放器" }
            )
            if (state == "started") {
                startedTracks.add(track)
            } else {
                pausedTracks.add(track)
            }
        }

        val selectedMap = LinkedHashMap<Int, String>()
        val newStartedSet = LinkedHashSet<Int>()
        for (t in startedTracks.sortedByDescending { it.piid }) {
            selectedMap[t.sessionId] = t.packageName
            newStartedSet.add(t.sessionId)
            syncedActiveSessions.add(t.sessionId)
        }

        // CRITICAL ANTI-BLAST RULE FOR ANDROID 17:
        // Only retain a paused session if it was ALREADY attached & synced while `started` in this lifecycle!
        // Never attach fresh to a `state:paused` session while AudioOut_15 is in standby (`Active tracks: 0`).
        var pausedKept = 0
        for (t in pausedTracks.sortedByDescending { it.piid }) {
            if (t.sessionId in selectedMap) continue
            if (t.sessionId !in syncedActiveSessions) continue
            if (pausedKept >= 1) break
            selectedMap[t.sessionId] = t.packageName
            pausedKept++
        }

        // Prune syncedActiveSessions that no longer exist in started or kept paused
        syncedActiveSessions.retainAll(selectedMap.keys)

        val prevIdroid = idroidPlayingActive
        val prevStarted = startedSessionIds
        val resumedFromPause = newStartedSet.any { it !in prevStarted && sessionEffectsMap.containsKey(it) }
        val shouldResyncResumed = resumedFromPause && pendingResyncOnNextStart
        if (newStartedSet.isNotEmpty()) {
            pendingResyncOnNextStart = false
        }

        idroidPlayingActive = foundIdroidStarted
        startedSessionIds = newStartedSet

        val sessionsChanged = DolbyRepository.updateDumpDetectedSessions(selectedMap)
        if (sessionsChanged || prevIdroid != foundIdroidStarted || prevStarted != newStartedSet || shouldResyncResumed) {
            mainHandler.post {
                if (shouldResyncResumed) {
                    armWarmupOnActiveAppSessions()
                }
                lastAppliedDspState = null
                applyState(DolbyRepository.state.value)
                if (shouldResyncResumed) {
                    triggerAndroid17VolumeSyncHandshake()
                }
            }
        }
    }

    private fun armWarmupOnActiveAppSessions() {
        for (holder in sessionEffectsMap.values) {
            if (holder.sessionId != GLOBAL_SESSION_ID) {
                holder.warmingUp = true
                try {
                    holder.dp.setInputGainAllChannelsTo(SAFE_MUTE_ATTACH_GAIN_DB)
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun syncCurrentMediaVolume() {
        try {
            val cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(0)
            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            DolbyRepository.updateMediaVolumeRatio(cur.toFloat() / maxVol.toFloat())
        } catch (_: Throwable) {
        }
    }

    fun onSessionOpened(sessionId: Int) {
        if (sessionId <= 0) return
        if (!hasDumpPermission()) {
            applyState(DolbyRepository.state.value)
        } else {
            triggerPlaybackSessionScan(withFollowUp = true)
        }
    }

    fun onSessionClosed(sessionId: Int) {
        if (sessionId <= 0) return
        syncedActiveSessions.remove(sessionId)
        releaseSession(sessionId)
        applyState(DolbyRepository.state.value)
    }

    @Synchronized
    fun forceRebindAll() {
        lastAppliedDspState = null
        val nonPlayingIds = sessionEffectsMap.keys.filter { it !in startedSessionIds }
        for (sid in nonPlayingIds) {
            syncedActiveSessions.remove(sid)
            releaseSession(sid)
        }
        refreshOutputDeviceStateOnly()
        syncCurrentMediaVolume()
        triggerPlaybackSessionScan(withFollowUp = false)
        applyState(DolbyRepository.state.value)
    }

    @Synchronized
    fun applyState(state: DolbyUiState) {
        val dspRelevantState = state.copy(
            activeSessionCount = 0,
            attachedSessionSummary = "",
            globalMixAttached = false,
            enhancedDumpEnabled = false
        )
        val dumpMode = hasDumpPermission()
        val knownIds = DolbyRepository.activeSessions.value.keys.filter { sid ->
            sid > 0 && (!dumpMode || sid in syncedActiveSessions)
        }
        val shouldHaveGlobal = state.globalMixFallback && knownIds.isEmpty() && !idroidPlayingActive
        val expectedKeys = buildSet {
            addAll(knownIds)
            if (shouldHaveGlobal) add(GLOBAL_SESSION_ID)
        }
        if (state.effectiveDspActive &&
            lastAppliedDspState == dspRelevantState &&
            sessionEffectsMap.keys == expectedKeys &&
            sessionEffectsMap.values.none { it.warmingUp }
        ) {
            publishRuntimeStatus()
            return
        }
        lastAppliedDspState = if (state.effectiveDspActive) dspRelevantState else null

        if (!state.effectiveDspActive) {
            val closedWhenOff = sessionEffectsMap.keys.filter { it != GLOBAL_SESSION_ID && it !in knownIds }
            for (sid in closedWhenOff) {
                releaseSession(sid)
            }
            for (sid in sessionEffectsMap.keys) {
                applyStateToSession(sid, state)
            }
            publishRuntimeStatus()
            return
        }

        // 1. Attach active per-app media player sessions (sessionId > 0) with -65dB Mute-First Anti-Blast Handshake
        var newlyAttachedAppSession = false
        for (sid in knownIds) {
            if (ensureSessionAttached(sid)) {
                newlyAttachedAppSession = true
            }
        }
        // Remove closed app sessions
        val staleIds = sessionEffectsMap.keys.filter { it != GLOBAL_SESSION_ID && it !in knownIds }
        for (sid in staleIds) {
            releaseSession(sid)
        }

        val activeAppDpCount = sessionEffectsMap.keys.count { it != GLOBAL_SESSION_ID }

        // 2. Prevent 2x double-processing & auto-bypass iDroid: only attach Global Mix (Session 0)
        //    when no per-app DP session is active AND iDroid is not actively playing.
        if (state.globalMixFallback && activeAppDpCount == 0 && !idroidPlayingActive) {
            ensureSessionAttached(GLOBAL_SESSION_ID)
        } else {
            releaseSession(GLOBAL_SESSION_ID)
        }

        for (sid in sessionEffectsMap.keys) {
            applyStateToSession(sid, state)
        }

        if (newlyAttachedAppSession) {
            triggerAndroid17VolumeSyncHandshake()
        }

        publishRuntimeStatus()
    }

    private fun refreshOutputDeviceAndReapply() {
        refreshOutputDeviceStateOnly()
        syncCurrentMediaVolume()
        val hasAppSessions = sessionEffectsMap.keys.any { it != GLOBAL_SESSION_ID }
        if (hasAppSessions) {
            if (startedSessionIds.isEmpty()) {
                pendingResyncOnNextStart = true
            } else {
                armWarmupOnActiveAppSessions()
            }
        }
        publishRuntimeStatus()
        lastAppliedDspState = null
        applyState(DolbyRepository.state.value)
        if (hasAppSessions && startedSessionIds.isNotEmpty()) {
            triggerAndroid17VolumeSyncHandshake()
        }
    }

    private fun refreshOutputDeviceStateOnly() {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        var foundHeadphone: AudioDeviceInfo? = null

        for (dev in outputs) {
            when (dev.type) {
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_USB_DEVICE,
                AudioDeviceInfo.TYPE_USB_ACCESSORY,
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_BLE_SPEAKER -> {
                    foundHeadphone = dev
                    break
                }
            }
        }

        if (foundHeadphone != null) {
            detectedHeadphone = true
            val prod = foundHeadphone.productName?.toString()?.trim().orEmpty()
            val typeLabel = when (foundHeadphone.type) {
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_WIRED_HEADSET -> "有线耳机"
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_USB_DEVICE -> "USB 数字耳机"
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLE_HEADSET -> "蓝牙耳机"
                else -> "外接耳机设备"
            }
            connectedDeviceName = if (prod.isNotEmpty() && !prod.equals("Android", ignoreCase = true)) {
                "$typeLabel · $prod"
            } else {
                typeLabel
            }
        } else {
            detectedHeadphone = false
            connectedDeviceName = "手机内置扬声器"
        }
    }

    private fun publishRuntimeStatus() {
        val dumpGranted = hasDumpPermission()
        val globalAttached = sessionEffectsMap.containsKey(GLOBAL_SESSION_ID)
        val activeMap = DolbyRepository.activeSessions.value
        val attachedAppIds = sessionEffectsMap.keys.filter { it != GLOBAL_SESSION_ID }
        val activePlayingAttached = attachedAppIds.filter { it in startedSessionIds }
        val displayIds = if (activePlayingAttached.isNotEmpty()) activePlayingAttached else attachedAppIds

        val summary = when {
            idroidPlayingActive && activePlayingAttached.isEmpty() -> {
                "iDroid 播放中 · 已自动直通避让"
            }
            displayIds.isNotEmpty() -> {
                val names = displayIds.joinToString(", ") { sid ->
                    val pkg = activeMap[sid].orEmpty().substringAfterLast('.')
                    if (pkg.isNotEmpty()) "$pkg(#$sid)" else "会话#$sid"
                }
                "独立音频流直通: $names"
            }
            globalAttached -> "全局输出混音 (Session 0)"
            dumpGranted -> "增强捕获待命 (播放音乐即自动直通)"
            else -> "未挂载 (需一次性 ADB 增强授权)"
        }

        DolbyRepository.updateRuntimeHardwareStatus(
            detectedHeadphone = detectedHeadphone,
            deviceName = connectedDeviceName,
            globalMixAttached = globalAttached,
            sessionCount = attachedAppIds.size,
            sessionSummary = summary,
            enhancedDumpEnabled = dumpGranted
        )
    }

    /**
     * Creates a single clean 20-band DynamicsProcessing instance (zero NXP Virtualizer!).
     * For per-app sessions (`sessionId > 0`), starts muted at `-65 dB` (`warmingUp = true`) BEFORE enabling
     * so Android 17's missing initial `EFFECT_CMD_SET_VOLUME` bug can NEVER blast 0 dBFS audio!
     */
    private fun ensureSessionAttached(sessionId: Int): Boolean {
        if (sessionEffectsMap.containsKey(sessionId)) return false

        try {
            val config = DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                2,
                true,
                IosCoreAudioTuningData.BAND_COUNT,
                true,
                IosCoreAudioTuningData.BAND_COUNT,
                false,
                0,
                true
            ).build()

            val dp = DynamicsProcessing(EFFECT_PRIORITY, sessionId, config)
            val needsAntiBlastHandshake = sessionId != GLOBAL_SESSION_ID
            if (needsAntiBlastHandshake) {
                dp.setInputGainAllChannelsTo(SAFE_MUTE_ATTACH_GAIN_DB)
                dp.enabled = true
            }
            sessionEffectsMap[sessionId] = SessionEffects(
                sessionId = sessionId,
                dp = dp,
                warmingUp = needsAntiBlastHandshake
            )
            return needsAntiBlastHandshake
        } catch (e: Throwable) {
            Log.w(TAG, "DynamicsProcessing attach skipped for session $sessionId: ${e.message}")
            return false
        }
    }

    /**
     * Android 17 (`CP2A.260605.016`) Anti-Blast Volume Handshake:
     * Forces AudioFlinger's `EffectChain::setVolume_l` to push the exact hardware `PortVol` (e.g. `-48 dB`)
     * into newly attached `DynamicsProcessing` across full `40ms` DEEP_BUFFER mixer cycles while `dp` is
     * safely muted at `-65 dB`, then smoothly fades `inputGain` into `-9.5 dB` iOS headroom.
     */
    private fun triggerAndroid17VolumeSyncHandshake() {
        mainHandler.post {
            mainHandler.removeCallbacksAndMessages(HANDSHAKE_TOKEN)
            suppressVolumeCallback = true

            val curNow = try {
                audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            } catch (_: Throwable) {
                -1
            }
            if (curNow < 0) {
                suppressVolumeCallback = false
                finishWarmupAndApply()
                return@post
            }

            if (handshakeRestoreVol < 0) {
                handshakeRestoreVol = curNow
            }
            val targetVol = handshakeRestoreVol
            val maxVol = try {
                audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            } catch (_: Throwable) {
                150
            }
            val nudgeVol = if (targetVol > 0) targetVol - 1 else (targetVol + 1).coerceAtMost(maxVol)

            attemptVolumeNudge(targetVol = targetVol, nudgeVol = nudgeVol, attempt = 0)
        }
    }

    private fun attemptVolumeNudge(targetVol: Int, nudgeVol: Int, attempt: Int) {
        HandlerCompat.postDelayed(mainHandler, {
            var nudgedOk = false
            try {
                val liveBefore = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                if (liveBefore != targetVol) {
                    nudgedOk = true
                } else {
                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, nudgeVol, 0)
                    val liveAfter = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                    nudgedOk = (liveAfter != targetVol)
                }
            } catch (_: Throwable) {
            }

            if (!nudgedOk && attempt < 5) {
                attemptVolumeNudge(targetVol = targetVol, nudgeVol = nudgeVol, attempt = attempt + 1)
                return@postDelayed
            }

            // Wait 75ms (> 1.5 DEEP_BUFFER 40ms cycles) so AudioOut_15 processes nudgeVol, then restore exact targetVol
            HandlerCompat.postDelayed(mainHandler, {
                try {
                    audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
                } catch (_: Throwable) {
                }
            }, HANDSHAKE_TOKEN, 75L)

            // Wait 135ms after nudge so targetVol is 100% latched into EffectChain, then soft intermediate fade-in (-22 dB)
            HandlerCompat.postDelayed(mainHandler, {
                suppressVolumeCallback = false
                for (holder in sessionEffectsMap.values) {
                    if (holder.warmingUp) {
                        try {
                            holder.dp.setInputGainAllChannelsTo(-22.0f)
                        } catch (_: Throwable) {
                        }
                    }
                }
            }, HANDSHAKE_TOKEN, 135L)

            // Complete fade-in to -9.5 dB iOS lossless headroom
            HandlerCompat.postDelayed(mainHandler, {
                handshakeRestoreVol = -1
                finishWarmupAndApply()
            }, HANDSHAKE_TOKEN, 180L)
        }, HANDSHAKE_TOKEN, if (attempt == 0) 35L else 95L)
    }

    private fun finishWarmupAndApply() {
        val latestState = DolbyRepository.state.value
        synchronized(this@DolbyDspEngine) {
            for (holder in sessionEffectsMap.values) {
                if (holder.warmingUp) {
                    holder.warmingUp = false
                    applyStateToSession(holder.sessionId, latestState)
                }
            }
        }
    }

    private fun applyStateToSession(sessionId: Int, state: DolbyUiState) {
        val holder = sessionEffectsMap[sessionId] ?: return
        val dp = holder.dp

        try {
            if (!state.effectiveDspActive) {
                applyUnityBypassToDp(holder)
                return
            }

            val inputGainDb = if (holder.warmingUp) {
                SAFE_MUTE_ATTACH_GAIN_DB
            } else {
                IosCoreAudioTuningData.IOS_PREGAIN_HEADROOM_DB
            }
            dp.setInputGainAllChannelsTo(inputGainDb)

            // Stage A: 20-Band PreEQ (32-bit Float measured iOS 27.2.1 / iPhone 14 AID8008 transfer curve)
            val iosPreEqDb = IosCoreAudioTuningData.computeIos20BandDb(state)
            val preEq = DynamicsProcessing.Eq(true, true, IosCoreAudioTuningData.BAND_COUNT)
            for (i in 0 until IosCoreAudioTuningData.BAND_COUNT) {
                val cutoff = IosCoreAudioTuningData.BAND_CUTOFFS_HZ[i]
                preEq.setBand(i, DynamicsProcessing.EqBand(true, cutoff, iosPreEqDb[i]))
            }
            dp.setPreEqAllChannelsTo(preEq)

            // Stage B: 20-Band MBC (Headroom- & PreEQ-compensated AUMeisterStueck 5ms/55ms dynamic compressor)
            val effectiveVol = if (state.detectedHeadphone) {
                state.mediaVolumeRatio.coerceAtMost(0.46f)
            } else {
                state.mediaVolumeRatio
            }
            val mbc = DynamicsProcessing.Mbc(true, true, IosCoreAudioTuningData.BAND_COUNT)
            for (i in 0 until IosCoreAudioTuningData.BAND_COUNT) {
                val cutoff = IosCoreAudioTuningData.BAND_CUTOFFS_HZ[i]
                val z = IosCoreAudioTuningData.getMbcBandSpec(
                    bandIndex = i,
                    preEqGainDb = iosPreEqDb[i],
                    volumeRatio = effectiveVol
                )
                mbc.setBand(
                    i,
                    DynamicsProcessing.MbcBand(
                        true,
                        cutoff,
                        z.attackMs,
                        z.releaseMs,
                        z.ratio,
                        z.thresholdDb,
                        6.0f,
                        -90f,
                        1.0f,
                        0f,
                        z.makeupDb
                    )
                )
            }
            dp.setMbcAllChannelsTo(mbc)

            // Stage C: AUControlFreak final safety ceiling (-0.2 dBFS, 0.0 dB postGain)
            val limiter = DynamicsProcessing.Limiter(
                true,
                true,
                0,
                1.0f,
                50.0f,
                20.0f,
                -0.2f,
                0.0f
            )
            dp.setLimiterAllChannelsTo(limiter)

            if (!dp.enabled) {
                dp.enabled = true
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Failed updating iOS CoreAudio DP on session $sessionId: ${e.message}")
        }
    }

    /**
     * Android 17 EffectChain `EFFECT_FLAG_VOLUME_CTRL` Glitch-Free Bypass:
     * Keeps `dp.enabled = true` on `sessionId > 0` with 0.0 dB unity passthrough stages so AudioFlinger
     * never hands off volume control back to AudioMixer (preventing 40ms 0 dBFS ramp blasts).
     */
    private fun applyUnityBypassToDp(holder: SessionEffects) {
        val dp = holder.dp
        if (holder.sessionId == GLOBAL_SESSION_ID) {
            dp.enabled = false
            return
        }

        dp.setInputGainAllChannelsTo(if (holder.warmingUp) SAFE_MUTE_ATTACH_GAIN_DB else 0.0f)

        val flatEq = DynamicsProcessing.Eq(true, false, IosCoreAudioTuningData.BAND_COUNT)
        for (i in 0 until IosCoreAudioTuningData.BAND_COUNT) {
            flatEq.setBand(i, DynamicsProcessing.EqBand(false, IosCoreAudioTuningData.BAND_CUTOFFS_HZ[i], 0f))
        }
        dp.setPreEqAllChannelsTo(flatEq)

        val flatMbc = DynamicsProcessing.Mbc(true, false, IosCoreAudioTuningData.BAND_COUNT)
        for (i in 0 until IosCoreAudioTuningData.BAND_COUNT) {
            flatMbc.setBand(
                i,
                DynamicsProcessing.MbcBand(
                    false,
                    IosCoreAudioTuningData.BAND_CUTOFFS_HZ[i],
                    10f,
                    80f,
                    1.0f,
                    -6.0f,
                    0f,
                    -90f,
                    1.0f,
                    0f,
                    0f
                )
            )
        }
        dp.setMbcAllChannelsTo(flatMbc)

        val flatLimiter = DynamicsProcessing.Limiter(true, false, 0, 1.0f, 50.0f, 1.0f, 0.0f, 0.0f)
        dp.setLimiterAllChannelsTo(flatLimiter)

        if (!dp.enabled) {
            dp.enabled = true
        }
    }

    private fun releaseSession(sessionId: Int) {
        val removed = sessionEffectsMap.remove(sessionId) ?: return
        try {
            if (sessionId == GLOBAL_SESSION_ID) {
                removed.dp.enabled = false
            }
            removed.dp.release()
        } catch (_: Throwable) {
        }
    }

    private fun releaseAllSessions() {
        syncedActiveSessions.clear()
        val keys = sessionEffectsMap.keys.toList()
        for (sid in keys) {
            releaseSession(sid)
        }
        publishRuntimeStatus()
    }
}
