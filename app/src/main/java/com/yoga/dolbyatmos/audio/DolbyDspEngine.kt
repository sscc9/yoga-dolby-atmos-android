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
import com.yoga.dolbyatmos.data.DolbyRepository
import com.yoga.dolbyatmos.model.DolbyUiState
import com.yoga.dolbyatmos.model.IosCoreAudioTuningData
import java.util.Calendar
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Hardware-verified Zero-Blast Engine (v1.3.4) for Android 17 (`vivo V2403A` / `CP2A.260605.016`):
 *
 * Live telemetry findings:
 * 1. Fresh attach mid-playback receives hardware `PortVol` (e.g. `-30.6 dB`) normally (`probeMax = -79.6 dBFS`).
 * 2. Force-Stop + Reopen mid-playback re-adopts the orphaned `EffectModule` (`State = 003`), where
 *    `DynamicsProcessing` resets internal `mVolume` to `0 dB` while `AudioFlinger` skips `EFFECT_CMD_SET_VOLUME`
 *    (because `EffectChain::mLeftVolume` didn't change), AND `dp.enabled = false` does NOT bypass the orphaned module.
 *
 * Fast 360ms Probe + Exact `getStreamVolumeDb` Software `PortVol` Compensation:
 * - Every newly attached per-app effect starts muted (`-65 dB` inside `Config`), steps to `-45 dB` after `70ms`,
 *   and measures real 50ms `AudioFlinger` output power (`dumpsys media.audio_flinger`) after `290ms`:
 *   - `Verdict.OK` (`PortVol` is active in hardware): fades smoothly to `-9.5 dB` (`Limiter.postGain = 0.0 dB`).
 *   - `Verdict.BLAST` (`PortVol` is missing in hardware): immediately engages `softwareVolumeFallback = true`,
 *     applying exact `currentPortVolDb()` (e.g. `-30.6 dB`) in `Limiter.postGain` (and `applyUnityBypassToDp`)
 *     so full iOS 27 DSP plays immediately at exact normal listening volume with ZERO blast and ZERO mute!
 *   - As soon as the user presses a physical volume key (`ACTION_VOLUME_CHANGED`), `AudioFlinger` latches hardware
 *     `PortVol` and `softwareVolumeFallback` seamlessly clears back to `0.0 dB` in real time.
 */
class DolbyDspEngine(context: Context) {

    companion object {
        private const val TAG = "IosCoreAudioDSP"
        private const val GLOBAL_SESSION_ID = 0
        private const val EFFECT_PRIORITY = 1000
        private const val ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
        private const val EXTRA_VOLUME_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"

        private const val SAFE_MUTE_GAIN_DB = -65.0f
        private const val PROBE_GAIN_DB = -45.0f
        private const val FADE_MID_OFFSET_DB = -12.5f

        private const val MUTE_SETTLE_MS = 70L
        private const val PROBE_WINDOW_MS = 290L
        private const val FADE_STEP_MS = 65L
        private const val SILENT_RETRY_MS = 320L

        private const val SKIP_VERIFY_PORTVOL_DB = -10f
        private const val MAX_SILENT_PROBES = 8
        private const val MAX_ATTACH_RETRIES = 6
        private const val PROBE_ELIGIBLE_WINDOW_MS = 15_000L

        private val PIID_REGEX = Regex("""\bpiid:(\d+)""")
        private val UID_REGEX = Regex("""\bu/pid:(\d+)/\d+""")
        private val STATE_REGEX = Regex("""\bstate:([A-Za-z_]+)""")
        private val USAGE_REGEX = Regex("""\busage=([A-Za-z_0-9]+)""")
        private val SESSION_REGEX = Regex("""\bsessionId:(\d+)""")
        private val SIGNAL_LINE_REGEX =
            Regex("""^\s*(\d{2})-(\d{2}) (\d{2}):(\d{2}):(\d{2})\.(\d{3}):\s*(.*)$""")
        private val WHITESPACE_REGEX = Regex("""\s+""")
        private val MEDIA_USAGES = setOf("USAGE_MEDIA", "USAGE_GAME", "USAGE_UNKNOWN")
    }

    private data class ParsedPlaybackTrack(
        val piid: Int,
        val uid: Int,
        val sessionId: Int,
        val state: String,
        val packageName: String
    )

    private enum class Phase { ENGAGING, ACTIVE }
    private enum class Verdict { OK, BLAST, SILENT_UNKNOWN }

    private class SessionEffects(
        val sessionId: Int,
        val dp: DynamicsProcessing
    ) {
        @Volatile var phase: Phase = Phase.ACTIVE
        @Volatile var softwareVolumeFallback: Boolean = false
        @Volatile var gainOverrideDb: Float? = null
        @Volatile var token: Any = Any()
        @Volatile var refEndWallMs: Long = 0L
        @Volatile var silentRetries: Int = 0
    }

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private val sessionEffectsMap = ConcurrentHashMap<Int, SessionEffects>()
    private val syncedActiveSessions: MutableSet<Int> = Collections.newSetFromMap(ConcurrentHashMap())
    private val attachRetryCount = ConcurrentHashMap<Int, Int>()

    @Volatile private var detectedHeadphone: Boolean = false
    @Volatile private var headphoneDeviceType: Int = AudioDeviceInfo.TYPE_WIRED_HEADPHONES
    @Volatile private var connectedDeviceName: String = "手机内置扬声器"
    @Volatile private var idroidPlayingActive: Boolean = false
    @Volatile private var startedSessionIds: Set<Int> = emptySet()
    @Volatile private var startedPiidBySession: Map<Int, Int> = emptyMap()

    // v1.3.6: Only sessions that were ALREADY playing/paused when this engine started can carry an orphaned
    // EffectModule from a Force-Stopped previous process, so only they need the BLAST probe. Sessions created later
    // (e.g. every new short video in Douyin) are fresh chains that always receive hardware PortVol; probing them is
    // unsafe because the thread-wide signal power also contains OTHER tracks (previous/preloaded video) and caused
    // false BLAST verdicts -> double attenuation (~-40 dB, "silent video until volume key").
    @Volatile private var startupScanDone: Boolean = false
    @Volatile private var engineStartMs: Long = 0L
    private val probeEligibleSessions: MutableSet<Int> = Collections.newSetFromMap(ConcurrentHashMap())

    private val uidPackageCache = ConcurrentHashMap<Int, String>()
    private val scanExecutor = Executors.newSingleThreadScheduledExecutor()
    private val rootExecutor = Executors.newSingleThreadExecutor()
    private var followUpScanFuture: ScheduledFuture<*>? = null

    private var lastAppliedDspState: DolbyUiState? = null
    @Volatile private var lastSyncedRootMaster: Boolean? = null
    @Volatile private var lastSyncedRootHpBypass: Boolean? = null

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            triggerPlaybackSessionScan(withFollowUp = true)
        }
    }

    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_VOLUME_CHANGED) return
            val streamType = intent.getIntExtra(EXTRA_VOLUME_STREAM_TYPE, -1)
            if (streamType == -1 || streamType == AudioManager.STREAM_MUSIC) {
                // Physical volume key or system slider change immediately pushes hardware PortVol into AudioFlinger's
                // EffectChain, so clear any temporary software PortVol fallback right away!
                var clearedFallback = false
                for (holder in sessionEffectsMap.values) {
                    if (holder.softwareVolumeFallback) {
                        holder.softwareVolumeFallback = false
                        clearedFallback = true
                    }
                }
                syncCurrentMediaVolume()
                if (clearedFallback) {
                    lastAppliedDspState = null
                    applyState(DolbyRepository.state.value)
                }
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
        engineStartMs = System.currentTimeMillis()
        val quickStatus = RootNativeEngineManager.probeStatusQuick(appContext)
        DolbyRepository.updateRootEngineStatus(quickStatus)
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
        syncRootEngineAsync(forceRemount = false)
        applyState(DolbyRepository.state.value)
        if (!quickStatus.isRootNativeActive) {
            triggerPlaybackSessionScan(withFollowUp = true)
        }
    }

    fun stop() {
        mainHandler.removeCallbacksAndMessages(null)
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
            rootExecutor.shutdownNow()
        } catch (_: Throwable) {
        }
        releaseAllSessions()
    }

    fun syncRootEngineAsync(forceRemount: Boolean = false) {
        val snapshot = DolbyRepository.state.value
        lastSyncedRootMaster = snapshot.masterEnabled
        lastSyncedRootHpBypass = snapshot.bypassOnHeadphone
        try {
            rootExecutor.execute {
                val status = RootNativeEngineManager.ensureMountedAndSync(
                    context = appContext,
                    masterEnabled = snapshot.masterEnabled,
                    bypassOnHeadphone = snapshot.bypassOnHeadphone,
                    forceRemount = forceRemount
                )
                mainHandler.post {
                    val prevRoot = DolbyRepository.state.value.rootNativeActive
                    DolbyRepository.updateRootEngineStatus(status)
                    if (status.isRootNativeActive != prevRoot) {
                        lastAppliedDspState = null
                        applyState(DolbyRepository.state.value)
                    } else {
                        publishRuntimeStatus()
                    }
                }
            }
        } catch (_: Throwable) {
        }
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
        if (RootNativeEngineManager.isDriverRegisteredInAudioFlinger()) return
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

    private fun scheduleDelayedScan(delayMs: Long) {
        if (!hasDumpPermission()) return
        try {
            scanExecutor.schedule({ scanActiveSessionsViaDump() }, delayMs, TimeUnit.MILLISECONDS)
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
        val newStartedPiids = HashMap<Int, Int>()
        for (t in startedTracks.sortedByDescending { it.piid }) {
            selectedMap[t.sessionId] = t.packageName
            newStartedSet.add(t.sessionId)
            syncedActiveSessions.add(t.sessionId)
            val prev = newStartedPiids[t.sessionId] ?: 0
            if (t.piid > prev) newStartedPiids[t.sessionId] = t.piid
        }

        var pausedKept = 0
        for (t in pausedTracks.sortedByDescending { it.piid }) {
            if (t.sessionId in selectedMap) continue
            if (t.sessionId !in syncedActiveSessions) continue
            if (pausedKept >= 1) break
            selectedMap[t.sessionId] = t.packageName
            pausedKept++
        }

        syncedActiveSessions.retainAll(selectedMap.keys)

        if (!startupScanDone) {
            startedTracks.forEach { probeEligibleSessions.add(it.sessionId) }
            pausedTracks.forEach { probeEligibleSessions.add(it.sessionId) }
            startupScanDone = true
            Log.i(TAG, "Startup probe-eligible sessions: $probeEligibleSessions")
        }

        val prevIdroid = idroidPlayingActive
        val prevStarted = startedSessionIds
        val prevPiids = startedPiidBySession

        // Pause->play or new AudioTrack (`piid` change) causes AudioFlinger to push hardware PortVol into EffectChain.
        // If a session was running on softwareVolumeFallback, re-probe cleanly so we switch back to hardware PortVol!
        val restartEdges = newStartedSet.filter { sid ->
            sid !in prevStarted || (prevPiids[sid] != null && prevPiids[sid] != newStartedPiids[sid])
        }.toSet()

        idroidPlayingActive = foundIdroidStarted
        startedSessionIds = newStartedSet
        startedPiidBySession = newStartedPiids

        val sessionsChanged = DolbyRepository.updateDumpDetectedSessions(selectedMap)
        if (sessionsChanged || prevIdroid != foundIdroidStarted || prevStarted != newStartedSet ||
            restartEdges.isNotEmpty()
        ) {
            mainHandler.post {
                lastAppliedDspState = null
                applyState(DolbyRepository.state.value)
                for (sid in restartEdges) {
                    val holder = sessionEffectsMap[sid] ?: continue
                    if (holder.softwareVolumeFallback && holder.phase == Phase.ACTIVE) {
                        holder.softwareVolumeFallback = false
                        startEngageSequence(holder, captureNewReference = true)
                    }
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
        syncRootEngineAsync(forceRemount = false)
        if (RootNativeEngineManager.isDriverRegisteredInAudioFlinger()) {
            refreshOutputDeviceStateOnly()
            syncCurrentMediaVolume()
            for (sid in sessionEffectsMap.keys.toList()) {
                releaseSession(sid)
            }
            publishRuntimeStatus()
            return
        }
        val nonPlayingIds = sessionEffectsMap.keys.filter { it != GLOBAL_SESSION_ID && it !in startedSessionIds }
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
        if (lastSyncedRootMaster != state.masterEnabled ||
            lastSyncedRootHpBypass != state.bypassOnHeadphone
        ) {
            syncRootEngineAsync(forceRemount = false)
        }

        val rootHalActive = state.rootNativeActive || RootNativeEngineManager.isDriverRegisteredInAudioFlinger()
        if (rootHalActive) {
            lastAppliedDspState = null
            if (sessionEffectsMap.isNotEmpty()) {
                for (sid in sessionEffectsMap.keys.toList()) {
                    releaseSession(sid)
                }
            }
            publishRuntimeStatus()
            return
        }

        val dspRelevantState = state.copy(
            activeSessionCount = 0,
            attachedSessionSummary = "",
            globalMixAttached = false,
            enhancedDumpEnabled = false,
            rootNativeActive = false,
            rootShellGranted = false,
            detectedRootManagerPkg = "",
            detectedRootManagerName = ""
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
            sessionEffectsMap.values.none { it.phase == Phase.ENGAGING }
        ) {
            publishRuntimeStatus()
            return
        }
        lastAppliedDspState = if (state.effectiveDspActive) dspRelevantState else null

        val newlyAttached = ArrayList<SessionEffects>()
        for (sid in knownIds) {
            if (sessionEffectsMap.containsKey(sid)) continue
            val needsProbe = needsStartupProbe(sid)
            val holder = createSessionEffect(sid, muteForProbe = needsProbe)
            if (holder != null) {
                if (needsProbe) {
                    newlyAttached.add(holder)
                }
                attachRetryCount.remove(sid)
            } else {
                val n = (attachRetryCount[sid] ?: 0) + 1
                attachRetryCount[sid] = n
                if (n <= MAX_ATTACH_RETRIES) {
                    lastAppliedDspState = null
                    scheduleDelayedScan(420L)
                }
            }
        }

        val staleIds = sessionEffectsMap.keys.filter { it != GLOBAL_SESSION_ID && it !in knownIds }
        for (sid in staleIds) {
            releaseSession(sid)
        }

        val activeAppDpCount = sessionEffectsMap.keys.count { it != GLOBAL_SESSION_ID }

        if (state.globalMixFallback && activeAppDpCount == 0 && !idroidPlayingActive) {
            if (!sessionEffectsMap.containsKey(GLOBAL_SESSION_ID)) {
                createSessionEffect(GLOBAL_SESSION_ID, muteForProbe = false)
            }
        } else {
            releaseSession(GLOBAL_SESSION_ID)
        }

        for (sid in sessionEffectsMap.keys) {
            applyStateToSession(sid, state)
        }

        for (holder in newlyAttached) {
            startEngageSequence(holder, captureNewReference = false)
        }

        publishRuntimeStatus()
    }

    private fun refreshOutputDeviceAndReapply() {
        refreshOutputDeviceStateOnly()
        syncCurrentMediaVolume()
        for (holder in sessionEffectsMap.values) {
            holder.softwareVolumeFallback = false
        }
        publishRuntimeStatus()
        lastAppliedDspState = null
        applyState(DolbyRepository.state.value)
        val latest = DolbyRepository.state.value
        if (latest.effectiveDspActive) {
            for (holder in sessionEffectsMap.values) {
                if (holder.sessionId == GLOBAL_SESSION_ID) continue
                if (holder.sessionId !in startedSessionIds) continue
                startEngageSequence(holder, captureNewReference = true)
            }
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
            headphoneDeviceType = foundHeadphone.type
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
        val rootHalActive = RootNativeEngineManager.isDriverRegisteredInAudioFlinger()
        val dumpGranted = hasDumpPermission()
        if (rootHalActive) {
            val curState = DolbyRepository.state.value
            val rootSummary = if (curState.rootShellGranted) {
                "Root 原生 C++ 直通 (48kHz / 32-bit Float)"
            } else {
                "Root 原生 C++ 底层已挂载"
            }
            DolbyRepository.updateRuntimeHardwareStatus(
                detectedHeadphone = detectedHeadphone,
                deviceName = connectedDeviceName,
                globalMixAttached = false,
                sessionCount = 1,
                sessionSummary = rootSummary,
                enhancedDumpEnabled = true
            )
            return
        }
        val globalAttached = sessionEffectsMap.containsKey(GLOBAL_SESSION_ID)
        val activeMap = DolbyRepository.activeSessions.value
        val appHolders = sessionEffectsMap.values.filter { it.sessionId != GLOBAL_SESSION_ID }
        val attachedAppIds = appHolders.map { it.sessionId }
        val activePlayingAttached = attachedAppIds.filter { it in startedSessionIds }
        val displayIds = if (activePlayingAttached.isNotEmpty()) activePlayingAttached else attachedAppIds

        val summary = when {
            appHolders.any { it.phase == Phase.ENGAGING } -> "正在静音校准音频电平…"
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

    private fun needsStartupProbe(sessionId: Int): Boolean {
        return sessionId != GLOBAL_SESSION_ID &&
            hasDumpPermission() &&
            sessionId in probeEligibleSessions &&
            System.currentTimeMillis() - engineStartMs <= PROBE_ELIGIBLE_WINDOW_MS &&
            currentPortVolDb() <= SKIP_VERIFY_PORTVOL_DB
    }

    private fun createSessionEffect(sessionId: Int, muteForProbe: Boolean): SessionEffects? {
        if (sessionEffectsMap.containsKey(sessionId)) return null
        val refEnd = System.currentTimeMillis()
        try {
            val builder = DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                2,
                true,
                IosCoreAudioTuningData.BAND_COUNT,
                true,
                IosCoreAudioTuningData.BAND_COUNT,
                false,
                0,
                true
            )
            if (muteForProbe) {
                builder.setInputGainAllChannelsTo(SAFE_MUTE_GAIN_DB)
            } else if (DolbyRepository.state.value.effectiveDspActive) {
                val curState = DolbyRepository.state.value
                val effVol = if (curState.detectedHeadphone) curState.mediaVolumeRatio.coerceAtMost(0.46f) else curState.mediaVolumeRatio
                builder.setInputGainAllChannelsTo(IosCoreAudioTuningData.getDynamicPregainHeadroomDb(effVol))
            }
            val dp = DynamicsProcessing(EFFECT_PRIORITY, sessionId, builder.build())
            val holder = SessionEffects(sessionId = sessionId, dp = dp)
            if (muteForProbe) {
                holder.phase = Phase.ENGAGING
                holder.gainOverrideDb = SAFE_MUTE_GAIN_DB
                holder.refEndWallMs = refEnd
                dp.setInputGainAllChannelsTo(SAFE_MUTE_GAIN_DB)
            }
            sessionEffectsMap[sessionId] = holder
            return holder
        } catch (e: Throwable) {
            Log.e(TAG, "DynamicsProcessing attach skipped for session $sessionId: ${e.message}")
            return null
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Fast 360ms Probe + Software PortVol Fallback
    // ---------------------------------------------------------------------------------------------

    private fun setHolderGain(holder: SessionEffects, gainDb: Float) {
        holder.gainOverrideDb = gainDb
        try {
            holder.dp.setInputGainAllChannelsTo(gainDb)
        } catch (_: Throwable) {
        }
    }

    private fun startEngageSequence(holder: SessionEffects, captureNewReference: Boolean) {
        if (holder.sessionId == GLOBAL_SESSION_ID) return
        if (!sessionEffectsMap.containsKey(holder.sessionId)) return
        val tk = Any()
        holder.token = tk
        holder.silentRetries = 0
        holder.softwareVolumeFallback = false
        if (captureNewReference) {
            holder.refEndWallMs = System.currentTimeMillis()
        }
        holder.phase = Phase.ENGAGING
        setHolderGain(holder, SAFE_MUTE_GAIN_DB)
        synchronized(this@DolbyDspEngine) {
            applyStateToSession(holder.sessionId, DolbyRepository.state.value)
        }
        publishRuntimeStatus()

        mainHandler.postDelayed({
            probeStep(holder, tk)
        }, MUTE_SETTLE_MS)
    }

    private fun probeStep(holder: SessionEffects, tk: Any) {
        if (holder.token !== tk || !sessionEffectsMap.containsKey(holder.sessionId)) return
        val portVolDb = currentPortVolDb()
        if (!hasDumpPermission() || portVolDb > SKIP_VERIFY_PORTVOL_DB ||
            holder.sessionId !in probeEligibleSessions ||
            System.currentTimeMillis() - engineStartMs > PROBE_ELIGIBLE_WINDOW_MS
        ) {
            completeEngage(holder, tk, useSoftwareFallback = false)
            return
        }

        setHolderGain(holder, PROBE_GAIN_DB)
        val probeAt = System.currentTimeMillis()

        mainHandler.postDelayed({
            if (holder.token !== tk) return@postDelayed
            val sid = holder.sessionId
            val refEnd = holder.refEndWallMs
            val livePortVol = currentPortVolDb()
            try {
                scanExecutor.execute {
                    val verdict = try {
                        measureVerdict(sid, refEnd, probeAt, livePortVol)
                    } catch (e: Throwable) {
                        Log.e(TAG, "Probe measure error: ${e.message}")
                        Verdict.SILENT_UNKNOWN
                    }
                    mainHandler.post { onVerdict(holder, tk, verdict) }
                }
            } catch (_: Throwable) {
                onVerdict(holder, tk, Verdict.SILENT_UNKNOWN)
            }
        }, PROBE_WINDOW_MS)
    }

    private fun onVerdict(holder: SessionEffects, tk: Any, verdict: Verdict) {
        if (holder.token !== tk || !sessionEffectsMap.containsKey(holder.sessionId)) return
        Log.e(TAG, "Engage verdict session=${holder.sessionId} verdict=$verdict retry=${holder.silentRetries}")
        when (verdict) {
            Verdict.OK -> {
                probeEligibleSessions.remove(holder.sessionId)
                completeEngage(holder, tk, useSoftwareFallback = false)
            }
            Verdict.BLAST -> completeEngage(holder, tk, useSoftwareFallback = true)
            Verdict.SILENT_UNKNOWN -> {
                holder.silentRetries++
                if (holder.silentRetries < MAX_SILENT_PROBES && holder.sessionId in startedSessionIds) {
                    // Song is currently in a silent break; stay safely at -45 dB and re-check in 320ms
                    mainHandler.postDelayed({ probeStep(holder, tk) }, SILENT_RETRY_MS)
                } else {
                    // Default safely to hardware OK if session paused or extended silence
                    probeEligibleSessions.remove(holder.sessionId)
                    completeEngage(holder, tk, useSoftwareFallback = false)
                }
            }
        }
    }

    private fun completeEngage(holder: SessionEffects, tk: Any, useSoftwareFallback: Boolean) {
        if (holder.token !== tk) return
        holder.softwareVolumeFallback = useSoftwareFallback
        val stateNow = DolbyRepository.state.value
        val targetInputDb = if (stateNow.effectiveDspActive) {
            val effVol = if (stateNow.detectedHeadphone) stateNow.mediaVolumeRatio.coerceAtMost(0.46f) else stateNow.mediaVolumeRatio
            IosCoreAudioTuningData.getDynamicPregainHeadroomDb(effVol)
        } else {
            if (useSoftwareFallback) currentPortVolDb() else 0.0f
        }
        // Set override field first so applyStateToSession sets Limiter postGain (-30.6 dB) BEFORE raising inputGain!
        holder.gainOverrideDb = targetInputDb + FADE_MID_OFFSET_DB
        synchronized(this@DolbyDspEngine) {
            applyStateToSession(holder.sessionId, stateNow)
        }

        mainHandler.postDelayed({
            if (holder.token !== tk) return@postDelayed
            holder.gainOverrideDb = null
            holder.phase = Phase.ACTIVE
            val latestState = DolbyRepository.state.value
            synchronized(this@DolbyDspEngine) {
                applyStateToSession(holder.sessionId, latestState)
            }
            publishRuntimeStatus()
        }, FADE_STEP_MS)
    }

    private fun currentPortVolDb(): Float {
        return try {
            val idx = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
            val devType = if (detectedHeadphone) headphoneDeviceType else AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            val db = audioManager.getStreamVolumeDb(AudioManager.STREAM_MUSIC, idx, devType)
            if (db.isNaN() || db.isInfinite()) -30f else db
        } catch (_: Throwable) {
            -30f
        }
    }

    private fun measureVerdict(sessionId: Int, refEndMs: Long, probeAtMs: Long, portVolDb: Float): Verdict {
        val bins = readSignalBins(sessionId)
        if (bins.isEmpty()) return Verdict.SILENT_UNKNOWN

        val probe = bins.filter { it.first >= probeAtMs + 80L }.map { it.second }
        if (probe.size < 2) return Verdict.SILENT_UNKNOWN
        val probeMax = probe.max()

        val base = bins.filter { it.first in (refEndMs - 1400L)..(refEndMs - 50L) && it.second > -90f }
            .map { it.second }

        // If both pre-attach window and probe window had virtually zero signal (< -93 dBFS), the song is in a silent gap
        if (probeMax < -93f && (base.isEmpty() || base.max() < -88f)) {
            return Verdict.SILENT_UNKNOWN
        }

        // Empirically verified threshold across all volumes:
        // At portVol = -30.6 dB: healthy probeMax = -79.6 dBFS (max 0 dBFS sine = -66.6 dBFS);
        // missing-PortVol blast probeMax = -49.8 ~ -42.6 dBFS; threshold = -59.9 dBFS (20 dB margin!).
        val threshold = -40.0f + portVolDb * 0.65f
        Log.e(
            TAG,
            "Probe s=$sessionId probeMax=$probeMax portVol=$portVolDb thresh=$threshold baseN=${base.size}"
        )
        return if (probeMax > threshold) Verdict.BLAST else Verdict.OK
    }

    private fun readSignalBins(sessionId: Int): List<Pair<Long, Float>> {
        val lines = try {
            val proc = ProcessBuilder("/system/bin/dumpsys", "media.audio_flinger")
                .redirectErrorStream(true)
                .start()
            try {
                val out = proc.inputStream.bufferedReader().readLines()
                proc.waitFor(1500L, TimeUnit.MILLISECONDS)
                out
            } finally {
                try {
                    proc.destroy()
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
            return emptyList()
        }

        val starts = lines.indices.filter { lines[it].startsWith("Output thread ") }
        var blockStart = -1
        var blockEnd = lines.size
        val marker = "effects for session $sessionId"
        for ((k, s) in starts.withIndex()) {
            val e = if (k + 1 < starts.size) starts[k + 1] else lines.size
            if ((s until e).any { lines[it].trimEnd().endsWith(marker) }) {
                blockStart = s
                blockEnd = e
                break
            }
        }
        if (blockStart < 0) return emptyList()

        val histIdx = (blockStart until blockEnd).firstOrNull {
            lines[it].contains("Signal power history (resolution: 50.0 ms)")
        } ?: return emptyList()

        val now = Calendar.getInstance()
        val bins = ArrayList<Pair<Long, Float>>(256)
        var i = histIdx + 1
        while (i < blockEnd) {
            val m = SIGNAL_LINE_REGEX.find(lines[i]) ?: break
            val g = m.groupValues
            val cal = Calendar.getInstance().apply {
                set(Calendar.MONTH, g[1].toInt() - 1)
                set(Calendar.DAY_OF_MONTH, g[2].toInt())
                set(Calendar.HOUR_OF_DAY, g[3].toInt())
                set(Calendar.MINUTE, g[4].toInt())
                set(Calendar.SECOND, g[5].toInt())
                set(Calendar.MILLISECOND, g[6].toInt())
                if (timeInMillis > now.timeInMillis + 86_400_000L) add(Calendar.YEAR, -1)
            }
            val baseMs = cal.timeInMillis
            val values = g[7].replace("[", " ").substringBefore("]").trim()
                .split(WHITESPACE_REGEX)
                .mapNotNull { it.toFloatOrNull() }
            values.forEachIndexed { j, v -> bins.add(Pair(baseMs + j * 50L, v)) }
            i++
        }
        return bins
    }

    // ---------------------------------------------------------------------------------------------
    // Effect parameter application
    // ---------------------------------------------------------------------------------------------

    private fun applyStateToSession(sessionId: Int, state: DolbyUiState) {
        val holder = sessionEffectsMap[sessionId] ?: return
        val dp = holder.dp

        try {
            if (!state.effectiveDspActive) {
                applyUnityBypassToDp(holder)
                return
            }

            val effectiveVol = if (state.detectedHeadphone) {
                state.mediaVolumeRatio.coerceAtMost(0.46f)
            } else {
                state.mediaVolumeRatio
            }
            val inputGainDb = holder.gainOverrideDb ?: IosCoreAudioTuningData.getDynamicPregainHeadroomDb(effectiveVol)
            if (inputGainDb <= PROBE_GAIN_DB) {
                dp.setInputGainAllChannelsTo(inputGainDb)
            }

            // Stage A: 20-Band PreEQ (5-node deconvolved iOS 27.2.1 / iPhone 14 AID8008 transfer curve)
            val iosPreEqDb = IosCoreAudioTuningData.computeIos20BandDb(state)
            val preEq = DynamicsProcessing.Eq(true, true, IosCoreAudioTuningData.BAND_COUNT)
            for (i in 0 until IosCoreAudioTuningData.BAND_COUNT) {
                val cutoff = IosCoreAudioTuningData.BAND_CUTOFFS_HZ[i]
                preEq.setBand(i, DynamicsProcessing.EqBand(true, cutoff, iosPreEqDb[i]))
            }
            dp.setPreEqAllChannelsTo(preEq)

            // Stage B: 20-Band MBC (Bass-immune AUMeisterStueck 5ms/55ms dynamic compressor)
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

            // Stage C: AUControlFreak safety ceiling (-0.2 dBFS) + Software PortVol Fallback when AudioFlinger
            // omits initial EFFECT_CMD_SET_VOLUME on re-adopted orphaned EffectModules!
            val postGainDb = if (holder.softwareVolumeFallback && sessionId != GLOBAL_SESSION_ID) {
                currentPortVolDb()
            } else {
                0.0f
            }
            val limiter = DynamicsProcessing.Limiter(
                true,
                true,
                0,
                1.0f,
                50.0f,
                20.0f,
                -0.2f,
                postGainDb
            )
            dp.setLimiterAllChannelsTo(limiter)
            if (inputGainDb > PROBE_GAIN_DB) {
                dp.setInputGainAllChannelsTo(inputGainDb)
            }

            if (!dp.enabled) {
                dp.enabled = true
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Failed updating iOS CoreAudio DP on session $sessionId: ${e.message}")
        }
    }

    private fun applyUnityBypassToDp(holder: SessionEffects) {
        val dp = holder.dp
        if (holder.sessionId == GLOBAL_SESSION_ID) {
            dp.enabled = false
            return
        }

        val bypassGainDb = holder.gainOverrideDb
            ?: if (holder.softwareVolumeFallback) currentPortVolDb() else 0.0f
        dp.setInputGainAllChannelsTo(bypassGainDb)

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
        probeEligibleSessions.remove(sessionId)
        val removed = sessionEffectsMap.remove(sessionId) ?: return
        removed.token = Any()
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
