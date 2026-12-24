package com.yoga.dolbyatmos.audio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.audiofx.DynamicsProcessing
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.yoga.dolbyatmos.data.DolbyRepository
import com.yoga.dolbyatmos.model.DolbyUiState
import com.yoga.dolbyatmos.model.IosCoreAudioTuningData
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure iOS 27 CoreAudio DSP Engine (v1.3.5-Final, non-ADB edition).
 * Identical audio pipeline and Session 0 / broadcast session behavior to v1.3.5 without ADB DUMP.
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
        private const val FADE_STEP_MS = 65L
        private const val MAX_ATTACH_RETRIES = 6
    }

    private enum class Phase { ENGAGING, ACTIVE }

    private class SessionEffects(
        val sessionId: Int,
        val dp: DynamicsProcessing
    ) {
        @Volatile var phase: Phase = Phase.ACTIVE
        @Volatile var gainOverrideDb: Float? = null
        @Volatile var token: Any = Any()
    }

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private val sessionEffectsMap = ConcurrentHashMap<Int, SessionEffects>()
    private val attachRetryCount = ConcurrentHashMap<Int, Int>()

    @Volatile private var detectedHeadphone: Boolean = false
    @Volatile private var connectedDeviceName: String = "手机内置扬声器"

    private var lastAppliedDspState: DolbyUiState? = null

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
    }

    fun stop() {
        mainHandler.removeCallbacksAndMessages(null)
        try {
            audioManager.unregisterAudioDeviceCallback(deviceCallback)
        } catch (_: Exception) {
        }
        try {
            appContext.unregisterReceiver(volumeReceiver)
        } catch (_: Throwable) {
        }
        releaseAllSessions()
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
        lastAppliedDspState = null
        val appIds = sessionEffectsMap.keys.filter { it != GLOBAL_SESSION_ID }
        for (sid in appIds) {
            releaseSession(sid)
        }
        refreshOutputDeviceStateOnly()
        syncCurrentMediaVolume()
        applyState(DolbyRepository.state.value)
    }

    @Synchronized
    fun applyState(state: DolbyUiState) {
        val dspRelevantState = state.copy(
            activeSessionCount = 0,
            attachedSessionSummary = "",
            globalMixAttached = false
        )
        val knownIds = DolbyRepository.activeSessions.value.keys.filter { sid -> sid > 0 }
        val shouldHaveGlobal = state.globalMixFallback && knownIds.isEmpty()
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
            val holder = createSessionEffect(sid)
            if (holder != null) {
                newlyAttached.add(holder)
                attachRetryCount.remove(sid)
            } else {
                val n = (attachRetryCount[sid] ?: 0) + 1
                attachRetryCount[sid] = n
                if (n <= MAX_ATTACH_RETRIES) {
                    lastAppliedDspState = null
                }
            }
        }

        val staleIds = sessionEffectsMap.keys.filter { it != GLOBAL_SESSION_ID && it !in knownIds }
        for (sid in staleIds) {
            releaseSession(sid)
        }

        val activeAppDpCount = sessionEffectsMap.keys.count { it != GLOBAL_SESSION_ID }

        if (state.globalMixFallback && activeAppDpCount == 0) {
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
            startEngageSequence(holder)
        }

        publishRuntimeStatus()
    }

    private fun refreshOutputDeviceAndReapply() {
        refreshOutputDeviceStateOnly()
        syncCurrentMediaVolume()
        publishRuntimeStatus()
        lastAppliedDspState = null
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
        val globalAttached = sessionEffectsMap.containsKey(GLOBAL_SESSION_ID)
        val activeMap = DolbyRepository.activeSessions.value
        val appHolders = sessionEffectsMap.values.filter { it.sessionId != GLOBAL_SESSION_ID }
        val attachedAppIds = appHolders.map { it.sessionId }

        val summary = when {
            appHolders.any { it.phase == Phase.ENGAGING } -> "正在静音校准音频电平…"
            attachedAppIds.isNotEmpty() -> {
                val names = attachedAppIds.joinToString(", ") { sid ->
                    val pkg = activeMap[sid].orEmpty().substringAfterLast('.')
                    if (pkg.isNotEmpty()) "$pkg(#$sid)" else "会话#$sid"
                }
                "独立音频流直通: $names"
            }
            globalAttached -> "全局输出混音 (Session 0)"
            else -> "未挂载 (等待音频流)"
        }

        DolbyRepository.updateRuntimeHardwareStatus(
            detectedHeadphone = detectedHeadphone,
            deviceName = connectedDeviceName,
            globalMixAttached = globalAttached,
            sessionCount = attachedAppIds.size,
            sessionSummary = summary
        )
    }

    private fun createSessionEffect(sessionId: Int): SessionEffects? {
        if (sessionEffectsMap.containsKey(sessionId)) return null
        val isApp = sessionId != GLOBAL_SESSION_ID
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
                dp.setInputGainAllChannelsTo(SAFE_MUTE_GAIN_DB)
            }
            sessionEffectsMap[sessionId] = holder
            return holder
        } catch (e: Throwable) {
            Log.e(TAG, "DynamicsProcessing attach skipped for session $sessionId: ${e.message}")
            return null
        }
    }

    private fun setHolderGain(holder: SessionEffects, gainDb: Float) {
        holder.gainOverrideDb = gainDb
        try {
            holder.dp.setInputGainAllChannelsTo(gainDb)
        } catch (_: Throwable) {
        }
    }

    private fun startEngageSequence(holder: SessionEffects) {
        if (holder.sessionId == GLOBAL_SESSION_ID) return
        if (!sessionEffectsMap.containsKey(holder.sessionId)) return
        val tk = Any()
        holder.token = tk
        holder.phase = Phase.ENGAGING
        setHolderGain(holder, SAFE_MUTE_GAIN_DB)
        synchronized(this@DolbyDspEngine) {
            applyStateToSession(holder.sessionId, DolbyRepository.state.value)
        }
        publishRuntimeStatus()

        mainHandler.postDelayed({
            if (holder.token !== tk || !sessionEffectsMap.containsKey(holder.sessionId)) return@postDelayed
            completeEngage(holder, tk)
        }, MUTE_SETTLE_MS)
    }

    private fun completeEngage(holder: SessionEffects, tk: Any) {
        if (holder.token !== tk) return
        val stateNow = DolbyRepository.state.value
        val targetInputDb = if (stateNow.effectiveDspActive) {
            IosCoreAudioTuningData.IOS_PREGAIN_HEADROOM_DB
        } else {
            0.0f
        }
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

            val inputGainDb = holder.gainOverrideDb ?: IosCoreAudioTuningData.IOS_PREGAIN_HEADROOM_DB
            if (inputGainDb <= PROBE_GAIN_DB) {
                dp.setInputGainAllChannelsTo(inputGainDb)
            }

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

            // Stage C: AUControlFreak safety ceiling (-0.2 dBFS)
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

        val bypassGainDb = holder.gainOverrideDb ?: 0.0f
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
        val keys = sessionEffectsMap.keys.toList()
        for (sid in keys) {
            releaseSession(sid)
        }
        publishRuntimeStatus()
    }
}
