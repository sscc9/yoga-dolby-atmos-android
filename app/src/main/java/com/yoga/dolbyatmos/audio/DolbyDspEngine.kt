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
import android.media.audiofx.Virtualizer
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.yoga.dolbyatmos.data.DolbyRepository
import com.yoga.dolbyatmos.model.ActiveEndpoint
import com.yoga.dolbyatmos.model.DolbyUiState
import com.yoga.dolbyatmos.model.EndpointOverride
import com.yoga.dolbyatmos.model.IosCoreAudioTuningData
import com.yoga.dolbyatmos.model.SoundEngineMode
import com.yoga.dolbyatmos.model.YogaDolbyTuningData
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.max

@Suppress("DEPRECATION")
class DolbyDspEngine(context: Context) {

    companion object {
        private const val TAG = "YogaDolbyDSP"
        private const val GLOBAL_SESSION_ID = 0
        private const val EFFECT_PRIORITY = 1000
        private const val ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
        private const val EXTRA_VOLUME_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE"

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

    private data class SessionEffects(
        val sessionId: Int,
        val dp: DynamicsProcessing?,
        val virtualizer: Virtualizer?
    )

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private val sessionEffectsMap = ConcurrentHashMap<Int, SessionEffects>()

    @Volatile
    private var detectedHeadphone: Boolean = false

    @Volatile
    private var connectedDeviceName: String = "手机内置扬声器"

    @Volatile
    private var idroidPlayingActive: Boolean = false

    @Volatile
    private var startedSessionIds: Set<Int> = emptySet()

    private val uidPackageCache = ConcurrentHashMap<Int, String>()
    private val scanExecutor = Executors.newSingleThreadScheduledExecutor()
    private var followUpScanFuture: ScheduledFuture<*>? = null

    private var lastAppliedYogaNonVolumeState: DolbyUiState? = null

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

        // Keep all actively playing sessions + up to 2 most recent paused sessions warm-attached
        val selectedMap = LinkedHashMap<Int, String>()
        val newStartedSet = LinkedHashSet<Int>()
        for (t in startedTracks.sortedByDescending { it.piid }) {
            selectedMap[t.sessionId] = t.packageName
            newStartedSet.add(t.sessionId)
        }
        var pausedKept = 0
        for (t in pausedTracks.sortedByDescending { it.piid }) {
            if (t.sessionId in selectedMap) continue
            if (pausedKept >= 2) break
            selectedMap[t.sessionId] = t.packageName
            pausedKept++
        }

        val prevIdroid = idroidPlayingActive
        val prevStarted = startedSessionIds
        idroidPlayingActive = foundIdroidStarted
        startedSessionIds = newStartedSet

        val sessionsChanged = DolbyRepository.updateDumpDetectedSessions(selectedMap)
        if (sessionsChanged || prevIdroid != foundIdroidStarted || prevStarted != newStartedSet) {
            mainHandler.post {
                lastAppliedYogaNonVolumeState = null
                applyState(DolbyRepository.state.value)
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
        applyState(DolbyRepository.state.value)
    }

    fun onSessionClosed(sessionId: Int) {
        if (sessionId <= 0) return
        releaseSession(sessionId)
        applyState(DolbyRepository.state.value)
    }

    @Synchronized
    fun forceRebindAll() {
        lastAppliedYogaNonVolumeState = null
        val nonPlayingIds = sessionEffectsMap.keys.filter { it !in startedSessionIds }
        for (sid in nonPlayingIds) {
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
            mediaVolumeRatio = if (state.engineMode == SoundEngineMode.IOS_COREAUDIO) state.mediaVolumeRatio else 0f,
            activeSessionCount = 0,
            attachedSessionSummary = "",
            globalMixAttached = false,
            enhancedDumpEnabled = false
        )
        val knownIds = DolbyRepository.activeSessions.value.keys.filter { it > 0 }
        val shouldHaveGlobal = state.globalMixFallback && knownIds.isEmpty() && !idroidPlayingActive
        val expectedKeys = buildSet {
            addAll(knownIds)
            if (shouldHaveGlobal) add(GLOBAL_SESSION_ID)
        }
        if (state.masterEnabled &&
            lastAppliedYogaNonVolumeState == dspRelevantState &&
            sessionEffectsMap.keys == expectedKeys
        ) {
            publishRuntimeStatus()
            return
        }
        lastAppliedYogaNonVolumeState = if (state.masterEnabled) dspRelevantState else null

        if (!state.masterEnabled) {
            val activeKnownIds = DolbyRepository.activeSessions.value.keys.filter { it > 0 }
            val closedWhenOff = sessionEffectsMap.keys.filter { it != GLOBAL_SESSION_ID && it !in activeKnownIds }
            for (sid in closedWhenOff) {
                releaseSession(sid)
            }
            for (sid in sessionEffectsMap.keys) {
                applyStateToSession(sid, state)
            }
            publishRuntimeStatus()
            return
        }

        // 1. Attach any active per-app media player sessions (sessionId > 0)
        val knownAppSessionIds = DolbyRepository.activeSessions.value.keys.filter { it > 0 }
        for (sid in knownAppSessionIds) {
            ensureSessionAttached(sid)
        }
        // Remove closed app sessions
        val staleIds = sessionEffectsMap.keys.filter { it != GLOBAL_SESSION_ID && it !in knownAppSessionIds }
        for (sid in staleIds) {
            releaseSession(sid)
        }

        val activeAppDpCount = sessionEffectsMap.entries.count { it.key != GLOBAL_SESSION_ID && it.value.dp != null }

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
        publishRuntimeStatus()
    }

    private fun refreshOutputDeviceAndReapply() {
        refreshOutputDeviceStateOnly()
        // Publish hardware change first so DolbyRepository switches endpoint-specific XML profile defaults!
        publishRuntimeStatus()
        applyState(DolbyRepository.state.value)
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
                else -> "外接音频设备"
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
        val globalAttached = sessionEffectsMap[GLOBAL_SESSION_ID]?.dp != null
        val activeMap = DolbyRepository.activeSessions.value
        val attachedAppIds = sessionEffectsMap.keys.filter { it != GLOBAL_SESSION_ID && sessionEffectsMap[it]?.dp != null }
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
            else -> "未挂载 (请在播放器均衡器菜单开启)"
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

    private fun ensureSessionAttached(sessionId: Int) {
        if (sessionEffectsMap.containsKey(sessionId)) return

        var dp: DynamicsProcessing? = null
        var virt: Virtualizer? = null

        try {
            // PostEQ disabled (false) because full 20-band EQ runs in PreEQ right before 20-band MBC/Regulator,
            // matching Dolby DAX3's exact [EQ -> MBC -> 20-Band Regulator -> Output Limiter] topology.
            val config = DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                2,
                true,
                YogaDolbyTuningData.BAND_COUNT,
                true,
                YogaDolbyTuningData.BAND_COUNT,
                false,
                0,
                true
            ).build()

            dp = DynamicsProcessing(EFFECT_PRIORITY, sessionId, config)
        } catch (e: Throwable) {
            Log.w(TAG, "DynamicsProcessing attach skipped for session $sessionId: ${e.message}")
        }

        try {
            virt = Virtualizer(EFFECT_PRIORITY, sessionId)
        } catch (e: Throwable) {
            Log.w(TAG, "Virtualizer attach skipped for session $sessionId: ${e.message}")
        }

        if (dp != null || virt != null) {
            sessionEffectsMap[sessionId] = SessionEffects(sessionId, dp, virt)
        }
    }

    private fun applyStateToSession(sessionId: Int, state: DolbyUiState) {
        val holder = sessionEffectsMap[sessionId] ?: return
        val activeEndpoint = if (state.endpointOverride == EndpointOverride.AUTO) {
            if (detectedHeadphone) ActiveEndpoint.HEADPHONE else ActiveEndpoint.SPEAKER
        } else {
            state.effectiveEndpoint
        }

        if (state.engineMode == SoundEngineMode.IOS_COREAUDIO) {
            applyIosCoreAudioToSession(sessionId, holder, state, activeEndpoint)
            return
        }

        val spec = YogaDolbyTuningData.getFactorySpec(activeEndpoint, state.currentProfile)
        val regHighDb = YogaDolbyTuningData.getRegulatorHighDb(activeEndpoint, state.currentProfile)
        val regLowDb = YogaDolbyTuningData.getRegulatorLowDb(activeEndpoint, state.currentProfile)

        // 1. 20-Band DynamicsProcessing (100% Verbatim PC XML Gain, EQ, MBC, and Regulator)
        holder.dp?.let { dp ->
            try {
                if (!state.masterEnabled) {
                    applyUnityBypassToDp(dp, sessionId)
                } else {
                    // Exact <pregain value="0"/> — ZERO artificial negative headroom attenuation!
                    dp.setInputGainAllChannelsTo(0f)

                    // Stage A: 20-Band PreEQ (exact VLLDP <audio-optimizer-bands> + CP IEQ/GEQ/Dialog/Bass/SlidingBass)
                    val composite20Db = YogaDolbyTuningData.computeComposite20BandDb(state, activeEndpoint)
                    val preEq = DynamicsProcessing.Eq(true, true, YogaDolbyTuningData.BAND_COUNT)
                    for (i in 0 until YogaDolbyTuningData.BAND_COUNT) {
                        val cutoff = YogaDolbyTuningData.BAND_CUTOFFS_HZ[i]
                        preEq.setBand(i, DynamicsProcessing.EqBand(true, cutoff, composite20Db[i]))
                    }
                    dp.setPreEqAllChannelsTo(preEq)

                    // Stage B: 20-Band MBC + DAX3 Regulator + <volmax-boost> + <mb-compressor-tuning>
                    val mbc = DynamicsProcessing.Mbc(true, true, YogaDolbyTuningData.BAND_COUNT)
                    val vlNorm = if (state.volumeLevelerEnabled) {
                        (state.volumeLevelerAmount / 10f).coerceIn(0f, 1f)
                    } else {
                        0f
                    }

                    val attackMs = when {
                        spec.vlldpMbcEnabled -> spec.vlldpMbcAttackMs // Exact 25ms from Speaker XML
                        state.volumeLevelerEnabled -> 15f
                        else -> spec.vlldpMbcAttackMs                 // Exact 10ms from XML
                    }
                    val releaseMs = when {
                        spec.vlldpMbcEnabled -> spec.vlldpMbcReleaseMs // Exact 200ms from Speaker XML
                        state.volumeLevelerEnabled -> 140f
                        else -> 80f
                    }

                    for (i in 0 until YogaDolbyTuningData.BAND_COUNT) {
                        val cutoff = YogaDolbyTuningData.BAND_CUTOFFS_HZ[i]

                        // Exact XML makeup gain: <volmax-boost> (+4dB or +6dB) + <mb-compressor-tuning> (+1.3125dB or +3dB)
                        val mbcGroupMakeupDb = if (spec.vlldpMbcEnabled) {
                            if (i < 3) spec.vlldpMbcLowGroupMakeupDb else spec.vlldpMbcHighGroupMakeupDb
                        } else {
                            0f
                        }
                        val vlUpwardDb = if (state.volumeLevelerEnabled) vlNorm * 1.5f else 0f
                        val totalMakeupDb = (spec.volmaxBoostDb + mbcGroupMakeupDb + vlUpwardDb).coerceIn(0f, 9.5f)

                        // Exact XML Regulator <threshold_low> (-12 dBFS on HP, -19.25..-22.75 dBFS on Speaker bass)
                        // lowered toward <volume-leveler-in-target value="-320"/> (-20 dBFS) when Volume Leveler is active
                        val baseLowThresh = if (totalMakeupDb >= 7.0f && regLowDb[i] > -14f) {
                            -14.0f
                        } else {
                            regLowDb[i]
                        }
                        val thresholdDb = if (state.volumeLevelerEnabled) {
                            minOf(baseLowThresh, -12.0f - vlNorm * 8.0f)
                        } else {
                            baseLowThresh
                        }.coerceIn(-36f, -4f)

                        // Closed-form DAX3 Regulator ratio so quiet/mid audio gets 100% of totalMakeupDb (+4 to +9 dB),
                        // while 0 dBFS peaks regulate cleanly to regHighDb[i] (0 dBFS on HP, -7.25..-10.75 dBFS on SPK bass)
                        val allowedSwingAboveThresh = (regHighDb[i] - thresholdDb - totalMakeupDb).coerceAtLeast(2.2f)
                        val regulatorRatio = (-thresholdDb) / allowedSwingAboveThresh
                        val minVlRatio = if (state.volumeLevelerEnabled) (1.5f + vlNorm * 1.3f) else 1.4f
                        val ratio = max(regulatorRatio, minVlRatio).coerceIn(1.35f, 8.0f)

                        mbc.setBand(
                            i,
                            DynamicsProcessing.MbcBand(
                                true,
                                cutoff,
                                attackMs,
                                releaseMs,
                                ratio,
                                thresholdDb,
                                6.0f,  // Smooth 6dB soft knee matching regulator-timbre-preservation=12
                                -90f,  // Exact <noise-gate-threshold value="-1440"/> (-1440 / 16 = -90.0 dBFS!)
                                1.0f,
                                0f,
                                totalMakeupDb
                            )
                        )
                    }
                    dp.setMbcAllChannelsTo(mbc)

                    // Stage C: Final transparent peak ceiling (-0.2 dBFS) + exact post-processing level matching
                    // Cancels Dolby's +4dB/+6dB volmax loudness jump strictly AFTER all 20-band EQ/MBC/Regulator
                    // processing finishes, preserving 100% of v1.1.0 tone & resonance at stock phone volume steps.
                    val postLevelMatchDb = -spec.volmaxBoostDb
                    val limiter = DynamicsProcessing.Limiter(
                        true,
                        true,
                        0,
                        1.0f,
                        45.0f,
                        20.0f,
                        -0.2f,
                        postLevelMatchDb
                    )
                    dp.setLimiterAllChannelsTo(limiter)

                    if (!dp.enabled) {
                        dp.enabled = true
                    }
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Failed updating DynamicsProcessing on session $sessionId: ${e.message}")
            }
        }

        // 2. Hardware Surround Virtualizer (<surround-decoder-enable> + <surround-boost>)
        //    NO 0.65f speaker reduction — 100% full strength on both Headphone and Speaker per XML!
        holder.virtualizer?.let { virt ->
            try {
                val shouldEnable = state.masterEnabled && state.surroundEnabled
                if (!shouldEnable) {
                    virt.enabled = false
                } else {
                    if (virt.strengthSupported) {
                        // In PC XML: surroundAmount=0 (Game) means decoder ON with 0 extra boost (550/1000 base width);
                        // surroundAmount=3 (Custom, +3dB) -> 730/1000; surroundAmount=6 (Dynamic/Movie, +6dB) -> 910/1000;
                        // surroundAmount=10 -> 1000/1000.
                        val strength = (550f + (state.surroundAmount.coerceIn(0f, 10f) / 10f) * 450f)
                            .toInt()
                            .coerceIn(0, 1000)
                            .toShort()
                        virt.setStrength(strength)
                    }
                    if (!virt.enabled) {
                        virt.enabled = true
                    }
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Failed updating Virtualizer on session $sessionId: ${e.message}")
            }
        }
    }

    private fun applyIosCoreAudioToSession(
        sessionId: Int,
        holder: SessionEffects,
        state: DolbyUiState,
        activeEndpoint: ActiveEndpoint
    ) {
        holder.dp?.let { dp ->
            try {
                if (!state.masterEnabled) {
                    applyUnityBypassToDp(dp, sessionId)
                } else {
                    dp.setInputGainAllChannelsTo(0f)

                    // Stage A: 20-Band PreEQ (32-bit Float measured iOS 27.2.1 / iPhone 14 AID8008 transfer curve)
                    val iosPreEqDb = IosCoreAudioTuningData.computeIos20BandDb(state, activeEndpoint)
                    val preEq = DynamicsProcessing.Eq(true, true, YogaDolbyTuningData.BAND_COUNT)
                    for (i in 0 until YogaDolbyTuningData.BAND_COUNT) {
                        val cutoff = YogaDolbyTuningData.BAND_CUTOFFS_HZ[i]
                        preEq.setBand(i, DynamicsProcessing.EqBand(true, cutoff, iosPreEqDb[i]))
                    }
                    dp.setPreEqAllChannelsTo(preEq)

                    // Stage B: 20-Band MBC (PreEQ-threshold-compensated AUMeisterStueck 5ms/55ms dynamic compressor)
                    val mbc = DynamicsProcessing.Mbc(true, true, YogaDolbyTuningData.BAND_COUNT)
                    for (i in 0 until YogaDolbyTuningData.BAND_COUNT) {
                        val cutoff = YogaDolbyTuningData.BAND_CUTOFFS_HZ[i]
                        val z = IosCoreAudioTuningData.getMbcBandSpec(
                            bandIndex = i,
                            preEqGainDb = iosPreEqDb[i],
                            activeEndpoint = activeEndpoint,
                            hpStyle = state.iosHeadphoneStyle,
                            volumeRatio = state.mediaVolumeRatio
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

                    // Stage C: AUControlFreak true-peak limiter (-0.2 dBFS) + K-weighted post-limiter level match
                    val postMatchDb = IosCoreAudioTuningData.getPostLevelMatchDb(
                        activeEndpoint = activeEndpoint,
                        hpStyle = state.iosHeadphoneStyle,
                        volumeRatio = state.mediaVolumeRatio
                    )
                    val limiter = DynamicsProcessing.Limiter(
                        true,
                        true,
                        0,
                        1.0f,
                        50.0f,
                        20.0f,
                        -0.2f,
                        postMatchDb
                    )
                    dp.setLimiterAllChannelsTo(limiter)

                    if (!dp.enabled) {
                        dp.enabled = true
                    }
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Failed updating iOS CoreAudio DP on session $sessionId: ${e.message}")
            }
        }

        holder.virtualizer?.let { virt ->
            try {
                val strength = IosCoreAudioTuningData.getVirtualizerStrength(activeEndpoint, state.iosHeadphoneStyle)
                val shouldEnable = state.masterEnabled && strength > 0
                if (!shouldEnable) {
                    virt.enabled = false
                } else {
                    if (virt.strengthSupported) {
                        virt.setStrength(strength)
                    }
                    if (!virt.enabled) {
                        virt.enabled = true
                    }
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Failed updating iOS AUXTC Virtualizer on session $sessionId: ${e.message}")
            }
        }
    }

    /**
     * Android 17 EffectChain `EFFECT_FLAG_VOLUME_CTRL` Glitch-Free Bypass:
     * On per-app DEEP_BUFFER sessions (sessionId > 0), calling `dp.enabled = false` forces AudioFlinger
     * to hand off `-35 dB` track volume control back to AudioMixer, causing a 1-buffer (40ms) 0 dBFS full-volume blast!
     * Keeping `dp.enabled = true` with 0.0 dB unity passthrough stages holds volume control seamlessly with zero spike.
     */
    private fun applyUnityBypassToDp(dp: DynamicsProcessing, sessionId: Int) {
        if (sessionId == GLOBAL_SESSION_ID) {
            dp.enabled = false
            return
        }
        dp.setInputGainAllChannelsTo(0f)
        val flatEq = DynamicsProcessing.Eq(true, false, YogaDolbyTuningData.BAND_COUNT)
        for (i in 0 until YogaDolbyTuningData.BAND_COUNT) {
            flatEq.setBand(i, DynamicsProcessing.EqBand(false, YogaDolbyTuningData.BAND_CUTOFFS_HZ[i], 0f))
        }
        dp.setPreEqAllChannelsTo(flatEq)

        val flatMbc = DynamicsProcessing.Mbc(true, false, YogaDolbyTuningData.BAND_COUNT)
        for (i in 0 until YogaDolbyTuningData.BAND_COUNT) {
            flatMbc.setBand(
                i,
                DynamicsProcessing.MbcBand(
                    false,
                    YogaDolbyTuningData.BAND_CUTOFFS_HZ[i],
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
            removed.dp?.enabled = false
            removed.dp?.release()
        } catch (_: Throwable) {
        }
        try {
            removed.virtualizer?.enabled = false
            removed.virtualizer?.release()
        } catch (_: Throwable) {
        }
    }

    private fun releaseAllSessions() {
        val keys = sessionEffectsMap.keys.toList()
        for (sid in keys) {
            releaseSession(sid)
        }
        publishRuntimeStatus()
    }
}
