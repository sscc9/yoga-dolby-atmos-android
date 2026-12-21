package com.yoga.dolbyatmos.audio

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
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
import kotlin.math.abs

/**
 * Safe-engage design (v1.3.3), based on live AudioFlinger captures on vivo Android 17:
 *
 * - Constructing a DynamicsProcessing on a session whose track is ALREADY playing (or re-adopting the
 *   orphaned effect left behind after the app was force-stopped) resets the effect's internal volume to
 *   unity, while AudioFlinger keeps its cached chain volume and does not resend it. Result: output jumps
 *   by exactly |PortVol| (e.g. +31 dB) until something makes AudioFlinger recompute track volume
 *   (volume key, pause/resume, new track).
 * - Third-party setStreamVolume() calls are silently ignored on this build, so we never touch system volume.
 *
 * Sequence for every per-app attach / re-verify:
 *   1. Create/keep the effect muted at -65 dB (set inside Config, so there is no unity window).
 *   2. Duck pulse: a short AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK request. The framework ducks the player with a
 *      VolumeShaper (the player app is not notified, it keeps playing), which changes the track volume and
 *      forces AudioFlinger to push the real volume into the effect again.
 *   3. Probe: raise to -45 dB and read the real output power of that output thread (dumpsys, DUMP permission),
 *      comparing it against the level right before we attached.
 *   4. Only if the level is consistent with correct volume, fade in. Otherwise retry once, then park:
 *      disable the effect (plain original sound, normal volume) and retry automatically on the next
 *      pause->play / next track of that session.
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
        private const val FADE_MID_GAIN_DB = -22.0f

        private const val DUCK_DELAY_MS = 140L
        private const val DUCK_HOLD_MS = 260L
        private const val AFTER_UNDUCK_MS = 380L
        private const val PROBE_SETTLE_MS = 360L
        private const val FADE_STEP_MS = 70L

        /** Below this much system attenuation a missing-volume error is small, so skip measuring. */
        private const val SKIP_VERIFY_PORTVOL_DB = -12f
        private const val MAX_ENGAGE_ATTEMPTS = 3
        private const val MAX_ATTACH_RETRIES = 6

        private val PIID_REGEX = Regex("""\bpiid:(\d+)""")
        private val UID_REGEX = Regex("""\bu/pid:(\d+)/\d+""")
        private val STATE_REGEX = Regex("""\bstate:([A-Za-z_]+)""")
        private val USAGE_REGEX = Regex("""\busage=([A-Za-z0-9_]+)""")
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

    private enum class Phase { ENGAGING, ACTIVE, PARKED }
    private enum class Verdict { OK, BLAST, UNKNOWN }

    private class SessionEffects(
        val sessionId: Int,
        val dp: DynamicsProcessing
    ) {
        @Volatile var phase: Phase = Phase.ACTIVE
        @Volatile var gainOverrideDb: Float? = null
        @Volatile var token: Any = Any()
        @Volatile var refEndWallMs: Long = 0L
        @Volatile var attempts: Int = 0
    }

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private val sessionEffectsMap = ConcurrentHashMap<Int, SessionEffects>()

    /** Sessions observed in `state:started` during this process lifetime (never attach to cold paused ones). */
    private val syncedActiveSessions: MutableSet<Int> = Collections.newSetFromMap(ConcurrentHashMap())

    private val attachRetryCount = ConcurrentHashMap<Int, Int>()

    @Volatile private var detectedHeadphone: Boolean = false
    @Volatile private var headphoneDeviceType: Int = AudioDeviceInfo.TYPE_WIRED_HEADPHONES
    @Volatile private var connectedDeviceName: String = "手机内置扬声器"
    @Volatile private var idroidPlayingActive: Boolean = false
    @Volatile private var startedSessionIds: Set<Int> = emptySet()
    @Volatile private var startedPiidBySession: Map<Int, Int> = emptyMap()

    private var duckInProgress = false
    private var activeDuckRequest: AudioFocusRequest? = null
    private val pendingDuckCallbacks = ArrayList<() -> Unit>()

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
            if (intent?.action != ACTION_VOLUME_CHANGED) return
            val streamType = intent.getIntExtra(EXTRA_VOLUME_STREAM_TYPE, -1)
            if (streamType == -1 || streamType == AudioManager.STREAM_MUSIC) {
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
        releaseDuckFocus()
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

        // Keep at most one paused session, and only if it was already seen playing in this lifecycle.
        var pausedKept = 0
        for (t in pausedTracks.sortedByDescending { it.piid }) {
            if (t.sessionId in selectedMap) continue
            if (t.sessionId !in syncedActiveSessions) continue
            if (pausedKept >= 1) break
            selectedMap[t.sessionId] = t.packageName
            pausedKept++
        }

        syncedActiveSessions.retainAll(selectedMap.keys)

        val prevIdroid = idroidPlayingActive
        val prevStarted = startedSessionIds
        val prevPiids = startedPiidBySession

        // Start edges (pause->play, or a brand-new track) on parked sessions -> retry safe engage.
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
                    if (holder.phase == Phase.PARKED) {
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
        val nonPlayingIds = sessionEffectsMap.keys.filter { it != GLOBAL_SESSION_ID && it !in startedSessionIds }
        for (sid in nonPlayingIds) {
            syncedActiveSessions.remove(sid)
            releaseSession(sid)
        }
        refreshOutputDeviceStateOnly()
        syncCurrentMediaVolume()
        triggerPlaybackSessionScan(withFollowUp = false)
        applyState(DolbyRepository.state.value)
        for (holder in sessionEffectsMap.values) {
            if (holder.phase == Phase.PARKED && holder.sessionId in startedSessionIds) {
                startEngageSequence(holder, captureNewReference = true)
            }
        }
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
            sessionEffectsMap.keys == expectedKeys
        ) {
            publishRuntimeStatus()
            return
        }
        lastAppliedDspState = if (state.effectiveDspActive) dspRelevantState else null

        // 1. Attach active per-app sessions (each new one goes through the muted safe-engage sequence)
        val newlyAttached = ArrayList<SessionEffects>()
        for (sid in knownIds) {
            if (sessionEffectsMap.containsKey(sid)) continue
            val holder = createSessionEffect(sid)
            if (holder != null) {
                newlyAttached.add(holder)
                attachRetryCount.remove(sid)
            } else {
                // Typical right after a force-stop: the orphaned effect is still held for a moment.
                val n = (attachRetryCount[sid] ?: 0) + 1
                attachRetryCount[sid] = n
                if (n <= MAX_ATTACH_RETRIES) {
                    lastAppliedDspState = null
                    scheduleDelayedScan(450L)
                }
            }
        }

        val staleIds = sessionEffectsMap.keys.filter { it != GLOBAL_SESSION_ID && it !in knownIds }
        for (sid in staleIds) {
            releaseSession(sid)
        }

        val activeAppDpCount = sessionEffectsMap.keys.count { it != GLOBAL_SESSION_ID }

        // 2. Global mix (Session 0) only when no per-app effect is active and iDroid is not playing.
        if (state.globalMixFallback && activeAppDpCount == 0 && !idroidPlayingActive) {
            if (!sessionEffectsMap.containsKey(GLOBAL_SESSION_ID)) {
                createSessionEffect(GLOBAL_SESSION_ID)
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
        publishRuntimeStatus()
        lastAppliedDspState = null
        applyState(DolbyRepository.state.value)
        // Route change while playing: re-verify every live per-app effect with the muted sequence.
        for (holder in sessionEffectsMap.values) {
            if (holder.sessionId == GLOBAL_SESSION_ID) continue
            if (holder.sessionId !in startedSessionIds) continue
            if (holder.phase == Phase.ACTIVE) {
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
        val dumpGranted = hasDumpPermission()
        val globalAttached = sessionEffectsMap.containsKey(GLOBAL_SESSION_ID)
        val activeMap = DolbyRepository.activeSessions.value
        val appHolders = sessionEffectsMap.values.filter { it.sessionId != GLOBAL_SESSION_ID }
        val attachedAppIds = appHolders.map { it.sessionId }
        val activePlayingAttached = attachedAppIds.filter { it in startedSessionIds }
        val displayIds = if (activePlayingAttached.isNotEmpty()) activePlayingAttached else attachedAppIds

        val summary = when {
            appHolders.any { it.phase == Phase.ENGAGING } -> "正在安全接管音频流（静音校验约 1 秒）"
            appHolders.isNotEmpty() && appHolders.all { it.phase == Phase.PARKED } ->
                "已安全旁路原声 · 暂停再播放即可接管（防爆音）"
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
     * Creates a 20-band DynamicsProcessing. Per-app effects are created already muted (-65 dB inside the
     * Config), so the engine re-initialisation never produces an audible unity-volume window.
     */
    private fun createSessionEffect(sessionId: Int): SessionEffects? {
        if (sessionEffectsMap.containsKey(sessionId)) return null
        val isApp = sessionId != GLOBAL_SESSION_ID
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
            if (isApp) {
                builder.setInputGainAllChannelsTo(SAFE_MUTE_GAIN_DB)
            }
            val dp = DynamicsProcessing(EFFECT_PRIORITY, sessionId, builder.build())
            val holder = SessionEffects(sessionId = sessionId, dp = dp)
            if (isApp) {
                holder.phase = Phase.ENGAGING
                holder.gainOverrideDb = SAFE_MUTE_GAIN_DB
                holder.refEndWallMs = refEnd
                dp.setInputGainAllChannelsTo(SAFE_MUTE_GAIN_DB)
            }
            sessionEffectsMap[sessionId] = holder
            return holder
        } catch (e: Throwable) {
            Log.w(TAG, "DynamicsProcessing attach skipped for session $sessionId: ${e.message}")
            return null
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Safe engage sequence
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
        holder.attempts = 0
        if (captureNewReference) {
            holder.refEndWallMs = System.currentTimeMillis()
        }
        holder.phase = Phase.ENGAGING
        setHolderGain(holder, SAFE_MUTE_GAIN_DB)
        try {
            if (!holder.dp.enabled) holder.dp.enabled = true
        } catch (_: Throwable) {
        }
        publishRuntimeStatus()

        mainHandler.postDelayed({
            if (holder.token !== tk) return@postDelayed
            runDuckPulse { probeStep(holder, tk) }
        }, DUCK_DELAY_MS)
    }

    private fun probeStep(holder: SessionEffects, tk: Any) {
        if (holder.token !== tk || !sessionEffectsMap.containsKey(holder.sessionId)) return
        setHolderGain(holder, PROBE_GAIN_DB)
        val probeAt = System.currentTimeMillis()

        mainHandler.postDelayed({
            if (holder.token !== tk) return@postDelayed
            val portVolDb = currentPortVolDb()
            if (!hasDumpPermission() || portVolDb > SKIP_VERIFY_PORTVOL_DB) {
                completeEngage(holder, tk)
                return@postDelayed
            }
            val sid = holder.sessionId
            val refEnd = holder.refEndWallMs
            try {
                scanExecutor.execute {
                    val verdict = try {
                        measureVerdict(sid, refEnd, probeAt, portVolDb)
                    } catch (e: Throwable) {
                        Log.w(TAG, "Probe measure failed: ${e.message}")
                        Verdict.UNKNOWN
                    }
                    mainHandler.post { onVerdict(holder, tk, verdict) }
                }
            } catch (_: Throwable) {
                onVerdict(holder, tk, Verdict.UNKNOWN)
            }
        }, PROBE_SETTLE_MS)
    }

    private fun onVerdict(holder: SessionEffects, tk: Any, verdict: Verdict) {
        if (holder.token !== tk || !sessionEffectsMap.containsKey(holder.sessionId)) return
        Log.i(TAG, "Safe-engage session ${holder.sessionId}: verdict=$verdict attempt=${holder.attempts}")
        when (verdict) {
            Verdict.OK -> completeEngage(holder, tk)
            Verdict.BLAST -> {
                holder.attempts++
                setHolderGain(holder, SAFE_MUTE_GAIN_DB)
                if (holder.attempts < MAX_ENGAGE_ATTEMPTS) {
                    mainHandler.postDelayed({
                        if (holder.token !== tk) return@postDelayed
                        runDuckPulse { probeStep(holder, tk) }
                    }, 120L)
                } else {
                    parkSession(holder)
                }
            }
            Verdict.UNKNOWN -> {
                holder.attempts++
                if (holder.attempts < MAX_ENGAGE_ATTEMPTS) {
                    setHolderGain(holder, SAFE_MUTE_GAIN_DB)
                    mainHandler.postDelayed({ probeStep(holder, tk) }, 400L)
                } else {
                    parkSession(holder)
                }
            }
        }
    }

    private fun completeEngage(holder: SessionEffects, tk: Any) {
        if (holder.token !== tk) return
        setHolderGain(holder, FADE_MID_GAIN_DB)
        mainHandler.postDelayed({
            if (holder.token !== tk) return@postDelayed
            holder.gainOverrideDb = null
            holder.phase = Phase.ACTIVE
            holder.attempts = 0
            val latestState = DolbyRepository.state.value
            synchronized(this@DolbyDspEngine) {
                applyStateToSession(holder.sessionId, latestState)
            }
            publishRuntimeStatus()
        }, FADE_STEP_MS)
    }

    /** Give the stream back to the system untouched (normal volume, no processing) until the next play edge. */
    private fun parkSession(holder: SessionEffects) {
        holder.token = Any()
        holder.phase = Phase.PARKED
        holder.attempts = 0
        setHolderGain(holder, SAFE_MUTE_GAIN_DB)
        try {
            holder.dp.enabled = false
        } catch (_: Throwable) {
        }
        Log.w(TAG, "Session ${holder.sessionId} parked (volume not confirmed) - waiting for next play edge")
        publishRuntimeStatus()
    }

    private fun runDuckPulse(onDone: () -> Unit) {
        pendingDuckCallbacks.add(onDone)
        if (duckInProgress) return
        duckInProgress = true

        val finish: () -> Unit = {
            duckInProgress = false
            val callbacks = pendingDuckCallbacks.toList()
            pendingDuckCallbacks.clear()
            callbacks.forEach { cb ->
                try {
                    cb()
                } catch (_: Throwable) {
                }
            }
        }

        val request = try {
            AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setWillPauseWhenDucked(false)
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener({ }, mainHandler)
                .build()
        } catch (_: Throwable) {
            null
        }

        val granted = try {
            request != null &&
                audioManager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } catch (_: Throwable) {
            false
        }

        if (!granted || request == null) {
            Log.w(TAG, "Duck pulse focus not granted")
            finish()
            return
        }
        activeDuckRequest = request
        mainHandler.postDelayed({
            releaseDuckFocus()
            mainHandler.postDelayed({ finish() }, AFTER_UNDUCK_MS)
        }, DUCK_HOLD_MS)
    }

    private fun releaseDuckFocus() {
        val req = activeDuckRequest ?: return
        activeDuckRequest = null
        try {
            audioManager.abandonAudioFocusRequest(req)
        } catch (_: Throwable) {
        }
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

    /**
     * Compares the real output power (per 50 ms) of the thread hosting [sessionId] while probing at -45 dB
     * against the level right before we touched the stream. Correct volume => roughly 36-42 dB quieter.
     * Missing volume => only (that - |PortVol|) quieter.
     */
    private fun measureVerdict(sessionId: Int, refEndMs: Long, probeAtMs: Long, portVolDb: Float): Verdict {
        val bins = readSignalBins(sessionId)
        if (bins.isEmpty()) return Verdict.UNKNOWN

        val probe = bins.filter { it.first >= probeAtMs + 120L }.map { it.second }
        if (probe.size < 2) return Verdict.UNKNOWN
        val probeMax = probe.max()

        val base = bins.filter { it.first in (refEndMs - 1400L)..(refEndMs - 60L) && it.second > -95f }
            .map { it.second }
            .sorted()

        val pv = abs(portVolDb)
        val threshold = if (base.size >= 4) {
            val ref = base[base.size / 2]
            ref - 38.75f + pv / 2f - 3f
        } else {
            -55f - pv / 2f - 3f
        }
        Log.i(
            TAG,
            "Probe session $sessionId: probeMax=$probeMax baseBins=${base.size} " +
                "ref=${base.getOrNull(base.size / 2)} portVol=$portVolDb threshold=$threshold"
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
            if (holder.phase == Phase.PARKED) {
                // Untouched original sound at normal system volume until the next play edge.
                if (dp.enabled) dp.enabled = false
                return
            }

            if (!state.effectiveDspActive) {
                applyUnityBypassToDp(holder)
                return
            }

            val inputGainDb = holder.gainOverrideDb ?: IosCoreAudioTuningData.IOS_PREGAIN_HEADROOM_DB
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
     * Keeps per-app effects enabled with 0 dB unity stages while bypassed (headphones / master off), so
     * AudioFlinger never hands volume control back and forth during playback.
     */
    private fun applyUnityBypassToDp(holder: SessionEffects) {
        val dp = holder.dp
        if (holder.sessionId == GLOBAL_SESSION_ID) {
            dp.enabled = false
            return
        }

        dp.setInputGainAllChannelsTo(holder.gainOverrideDb ?: 0.0f)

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
