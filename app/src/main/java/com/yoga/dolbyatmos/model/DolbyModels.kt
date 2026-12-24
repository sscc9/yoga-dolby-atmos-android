package com.yoga.dolbyatmos.model

import kotlin.math.sqrt

enum class ActiveEndpoint(val labelCn: String) {
    HEADPHONE("耳机输出 (iOS 27 原厂)"),
    SPEAKER("扬声器输出 (iOS 27 原厂)")
}

/**
 * Dual-Engine iOS 27.2.1 (`iPhone14,7` / `AID8008`) Restrained & Purified Acoustic Model (v1.4.0):
 * - Root Mode: Driven in AudioFlinger HAL by `libios27coreaudio.so` (`162,688 B` 6-node 1536-tap 2x2 NEON FIR +
 *   minimum-phase AULDNM de-glare + restrained `AUVirtualBass` + 2-pole Opto-RMS `AUMeisterStueck` natural dynamics).
 * - Rootless Mode: Upgraded 1:1 from the exact 6-node purified & restrained `162,688 B` FIR kernels:
 *   1. Full 6-node continuous equal-loudness `[10%, 38.7%, 57.4%, 76.2%, 94.9%, 100%]` including Apple `AUVariableEQV2`
 *      `el=0` restrained low-volume warmth (`+2.0 dB <300 Hz`, `0.0 dB` extra treble) and normal-music `AULDNM` silk treble.
 *   2. Restrained Opto-smooth MBC (`45 ms / 280 ms`, `1.28:1 -> 1.06:1` uncompressed natural breathing, `+0.35 dB` gentle makeup)
 *      eliminating fast pumping, digital fuzz, and "over-pushed" listening fatigue.
 */
object IosCoreAudioTuningData {

    const val BAND_COUNT = 20

    /** Baseline low-volume iOS audiomxd pre-EQ digital headroom (dB) */
    const val IOS_PREGAIN_HEADROOM_DB = -9.5f

    /** Exact 20 ERB band center frequencies (Hz) at 48kHz */
    val BAND_CENTERS_HZ = floatArrayOf(
        47f, 141f, 234f, 328f, 469f,
        656f, 844f, 1031f, 1313f, 1688f,
        2250f, 3000f, 3750f, 4688f, 5813f,
        7125f, 9000f, 11250f, 13875f, 19688f
    )

    /** Upper cutoff frequencies (Hz) for Android DynamicsProcessing 20-band filterbank */
    val BAND_CUTOFFS_HZ: FloatArray = FloatArray(BAND_COUNT) { i ->
        if (i < BAND_COUNT - 1) {
            sqrt(BAND_CENTERS_HZ[i] * BAND_CENTERS_HZ[i + 1])
        } else {
            20000f
        }
    }

    data class MbcZoneSpec(
        val attackMs: Float,
        val releaseMs: Float,
        val thresholdDb: Float,
        val ratio: Float,
        val makeupDb: Float
    )

    /** Node Low (vol = 0.1000): Apple AUVariableEQV2 el=0 restrained low-volume warmth (+2.0 dB <300Hz, 0.0 dB treble) */
    private val NODE_LOW_10P_20 = floatArrayOf(
        -1.48f,  14.37f,   9.50f,   4.41f,  -0.09f,
        -1.14f,  -1.53f,  -0.13f,   0.18f,   0.31f,
        -2.35f,  -4.06f,  -2.19f,   1.38f,   3.09f,
         3.52f,   3.54f,   4.71f,   5.40f,  -5.43f
    )

    /** Node 0 (vol = 0.3867): purified ERB response of root_cap_n0_39.idau (normal-music AULDNM silk treble) */
    private val NODE0_SPK_38P7_20 = floatArrayOf(
        -3.91f,  12.05f,   7.83f,   3.29f,  -0.75f,
        -1.43f,  -1.64f,  -0.13f,   0.26f,   0.45f,
        -2.17f,  -3.85f,  -1.97f,   1.60f,   3.32f,
         3.75f,   3.78f,   4.94f,   5.64f,  -5.20f
    )

    /** Node 1 (vol = 0.5742): purified ERB response of root_cap_n1_57.idau */
    private val NODE1_SPK_57P4_20 = floatArrayOf(
        -6.88f,   8.99f,   4.89f,   1.34f,  -1.84f,
        -1.91f,  -1.71f,  -0.18f,  -0.23f,  -0.22f,
        -3.02f,  -3.96f,  -1.96f,   1.79f,   3.32f,
         3.52f,   3.64f,   5.58f,   5.30f,  -5.83f
    )

    /** Node 2 (vol = 0.7617): purified ERB response of root_cap_n2_76.idau (-5.8dB @ 469Hz clarity scoop) */
    private val NODE2_SPK_76P2_20 = floatArrayOf(
       -11.07f,   7.67f,   3.52f,  -0.69f,  -5.81f,
        -4.41f,  -3.57f,  -0.23f,   0.71f,   0.52f,
        -2.27f,  -3.35f,  -1.54f,   2.05f,   3.74f,
         4.16f,   4.27f,   5.65f,   5.32f,  -5.33f
    )

    /** Node 3 (vol = 0.9492): purified ERB response of root_cap_n3_95.idau (tamed high-volume treble) */
    private val NODE3_SPK_94P9_20 = floatArrayOf(
       -14.09f,   9.02f,   6.69f,  -0.18f,  -9.01f,
        -5.60f,  -3.98f,   0.32f,   4.76f,   5.07f,
         2.13f,  -1.47f,  -0.44f,   2.91f,   4.76f,
         5.37f,   5.25f,   5.99f,   5.31f,  -4.74f
    )

    /** Node 4 (vol = 1.0000): purified ERB response of root_cap_n4_100.idau */
    private val NODE4_SPK_100P_20 = floatArrayOf(
       -12.75f,  10.44f,   8.29f,  -0.07f,  -8.16f,
        -5.26f,  -3.85f,   0.51f,   5.76f,   6.92f,
         4.08f,  -0.42f,   0.20f,   3.65f,   5.54f,
         6.18f,   5.91f,   6.50f,   5.65f,  -4.20f
    )

    private fun lerpCurve(a: FloatArray, b: FloatArray, t: Float): FloatArray {
        val clamped = t.coerceIn(0f, 1f)
        return FloatArray(BAND_COUNT) { i ->
            a[i] * (1f - clamped) + b[i] * clamped
        }
    }

    /**
     * Continuous 6-Node Restrained & Purified Equal-Loudness Interpolation across `[0.1000, 0.3867, 0.5742, 0.7617, 0.9492, 1.0000]`.
     */
    fun interpolateMeasuredVolumeCurve(volumeRatio: Float): FloatArray {
        val v = volumeRatio.coerceIn(0.02f, 1.0f)
        return when {
            v <= 0.3867f -> {
                val t = ((v - 0.1000f) / (0.3867f - 0.1000f)).coerceIn(0f, 1f)
                lerpCurve(NODE_LOW_10P_20, NODE0_SPK_38P7_20, t)
            }
            v <= 0.5742f -> {
                val t = ((v - 0.3867f) / (0.5742f - 0.3867f)).coerceIn(0f, 1f)
                lerpCurve(NODE0_SPK_38P7_20, NODE1_SPK_57P4_20, t)
            }
            v <= 0.7617f -> {
                val t = ((v - 0.5742f) / (0.7617f - 0.5742f)).coerceIn(0f, 1f)
                lerpCurve(NODE1_SPK_57P4_20, NODE2_SPK_76P2_20, t)
            }
            v <= 0.9492f -> {
                val t = ((v - 0.7617f) / (0.9492f - 0.7617f)).coerceIn(0f, 1f)
                lerpCurve(NODE2_SPK_76P2_20, NODE3_SPK_94P9_20, t)
            }
            else -> {
                val t = ((v - 0.9492f) / (1.0f - 0.9492f)).coerceIn(0f, 1f)
                lerpCurve(NODE3_SPK_94P9_20, NODE4_SPK_100P_20, t)
            }
        }
    }

    /**
     * Restrained Pre-Gain Headroom (for Rootless DynamicsProcessing):
     * Aligns 1:1 with the 162,688 B Restrained Root driver: -10.8 dB at 10% low volume -> -9.5 dB at 38.7% -> -8.05 dB at 76.2%+,
     * preserving natural Apple dynamic breathing room without ever slamming 0 dBFS limiters!
     */
    fun getDynamicPregainHeadroomDb(volumeRatio: Float): Float {
        val v = volumeRatio.coerceIn(0.02f, 1.0f)
        val lowTrim = if (v < 0.3867f) {
            -1.35f * ((0.3867f - v) / (0.3867f - 0.1000f)).coerceIn(0f, 1f)
        } else {
            0f
        }
        val volT = ((v - 0.3867f) / (0.7617f - 0.3867f)).coerceIn(0f, 1f)
        return IOS_PREGAIN_HEADROOM_DB + lowTrim + 1.45f * volT
    }

    fun computeIos20BandDb(state: DolbyUiState): FloatArray {
        if (!state.effectiveDspActive) return FloatArray(BAND_COUNT) { 0f }
        val effectiveVol = if (state.detectedHeadphone) {
            state.mediaVolumeRatio.coerceAtMost(0.46f)
        } else {
            state.mediaVolumeRatio
        }
        val base = interpolateMeasuredVolumeCurve(effectiveVol)
        if (!state.rootNativeActive) {
            // Restrained psychoacoustic upper-bass compensation matching vbDrive=2.45 (-2.0 dB Apple AUVirtualBass trim)
            val vbHi = if (effectiveVol <= 0.80f) 1.0f else (1.0f - (effectiveVol - 0.80f) * 4.0f).coerceAtLeast(0.20f)
            val vbLo = if (effectiveVol >= 0.25f) 1.0f else (0.65f + 0.35f * ((effectiveVol - 0.08f) / 0.17f).coerceAtLeast(0f))
            val vbScale = vbHi * vbLo
            base[1] += 0.45f * vbScale
            base[2] += 0.85f * vbScale
            base[3] += 0.25f * vbScale
        }
        return base
    }

    /**
     * Restrained Opto-Smooth AUMeisterStueck MBC for Rootless mode:
     * Slow 45ms/280ms smooth envelope eliminates fast pumping and micro-detail clutter; gentle 1.28:1 at low volume
     * relaxes smoothly to 1.06:1 (~1.0:1 pure uncompressed dynamics!) at >=65% volume.
     */
    fun getMbcBandSpec(
        bandIndex: Int,
        preEqGainDb: Float,
        volumeRatio: Float
    ): MbcZoneSpec {
        val v = volumeRatio.coerceIn(0.02f, 1.0f)
        val lowRelaxT = ((v - 0.15f) / (0.65f - 0.15f)).coerceIn(0f, 1f)
        val pregainDb = getDynamicPregainHeadroomDb(v)

        val isBassBand = bandIndex <= 2
        val baseInputThreshDb = if (isBassBand) -9.5f else -15.5f
        val compensatedThreshDb = (baseInputThreshDb + pregainDb + preEqGainDb).coerceIn(-48.0f, -0.8f)

        val ratio = if (isBassBand) {
            1.05f
        } else {
            1.28f - (1.28f - 1.06f) * lowRelaxT
        }
        val makeupDb = 0.35f

        return MbcZoneSpec(
            attackMs = if (isBassBand) 55.0f else 45.0f,
            releaseMs = 280.0f,
            thresholdDb = compensatedThreshDb,
            ratio = ratio,
            makeupDb = makeupDb
        )
    }
}

data class DolbyUiState(
    val masterEnabled: Boolean = true,
    val bypassOnHeadphone: Boolean = true,
    val mediaVolumeRatio: Float = 0.3867f,
    val excludeFromRecents: Boolean = true,
    val globalMixFallback: Boolean = true,
    val detectedHeadphone: Boolean = false,
    val connectedDeviceName: String = "手机内置扬声器",
    val activeSessionCount: Int = 0,
    val attachedSessionSummary: String = "等待音频流",
    val globalMixAttached: Boolean = false,
    val enhancedDumpEnabled: Boolean = false,
    val rootNativeActive: Boolean = false,
    val rootShellGranted: Boolean = false,
    val detectedRootManagerPkg: String = "",
    val detectedRootManagerName: String = ""
) {
    val effectiveEndpoint: ActiveEndpoint
        get() = if (detectedHeadphone) ActiveEndpoint.HEADPHONE else ActiveEndpoint.SPEAKER

    val effectiveDspActive: Boolean
        get() = masterEnabled && !(detectedHeadphone && bypassOnHeadphone)
}
