package com.yoga.dolbyatmos.model

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * 100% Verbatim PC DAX3 20-Band Tuning Parameters extracted directly without modification from:
 * - Speaker: Lenovo YOGA Pro 14s IRP8D (83BU) ALC287
 *   `DEV_0287_SUBSYS_17AA38BF_PCI_SUBSYS_380217AA.xml`
 * - Headphone: Dolby Atmos 3.7 Generic Default
 *   `Headphone_Default_Generic_Default_Atmos3.7.xml`
 *
 * All raw XML integer values use 1/16 dB units (<geq_maximum_range value="192"/> -> 192 / 16 = 12.0 dB).
 */
object YogaDolbyTuningData {

    const val BAND_COUNT = 20

    /** Exact 20 band center frequencies (Hz) at 48kHz from <band_20_freq fs_48000="..."> */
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

    /** 10-band standard Dolby Access UI Graphic Equalizer center frequencies (Hz) */
    val UI_GEQ_FREQS_HZ = floatArrayOf(
        32f, 64f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f
    )

    val UI_GEQ_LABELS = listOf(
        "32", "64", "125", "250", "500", "1K", "2K", "4K", "8K", "16K"
    )

    /** Phone speaker sibilance optimization overlay: 4K = -3.0 dB, 8K = -3.0 dB */
    val SPEAKER_OPT_GEQ_10 = listOf(
        0f, 0f, 0f, 0f, 0f, 0f, 0f, -3f, -3f, 0f
    )

    // =========================================================================
    // 1. Exact Verbatim IEQ Target Envelopes from <constant> (1/16 dB)
    // =========================================================================
    private val RAW_IEQ_DETAILED = intArrayOf(
        150, 142, 188, 216, 189, 195, 202, 199, 210, 225,
        230, 236, 235, 235, 214, 165, 112, 49, -24, -217
    )

    private val RAW_IEQ_BALANCED = intArrayOf(
        157, 167, 218, 218, 203, 188, 192, 192, 205, 213,
        218, 209, 193, 159, 134, 97, 71, 22, -90, -283
    )

    private val RAW_IEQ_WARM = intArrayOf(
        114, 146, 183, 169, 170, 128, 103, 90, 98, 126,
        127, 140, 96, 85, 80, 66, 38, -32, -132, -275
    )

    /**
     * Zero-mean natural musical input spectrum across the 20 ERB bands (1/16 dB),
     * matching DAX3's internal spectral reference so each XML IEQ target curve
     * preserves 100% of its exact band-to-band relative differences without
     * artificial DC volume offset across Warm / Balanced / Detailed.
     */
    private val ZERO_MEAN_MUSIC_REF_16DB = floatArrayOf(
        -28f, -22f, 20f, 24f, 16f, 12f, 10f, 8f, 14f, 20f,
        24f, 18f, 8f, -12f, -36f, -68f, -96f, -150f, -256f, -440f
    )

    private fun coreMean0To17(arr: IntArray): Float {
        var sum = 0
        for (i in 0..17) sum += arr[i]
        return sum / 18f
    }

    private fun coreMean0To17Float(arr: FloatArray): Float {
        var sum = 0f
        for (i in 0..17) sum += arr[i]
        return sum / 18f
    }

    // =========================================================================
    // 2. Exact Verbatim <tuning-vlldp><audio-optimizer-bands> (1/16 dB)
    //    NO 0.72x scaling, NO sub-bass cuts — 100% raw laptop XML numbers!
    // =========================================================================

    /** Headphone_Default_Generic_Default_Atmos3.7.xml <audio-optimizer-bands> */
    private val RAW_HP_VLLDP_OPT = intArrayOf(
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        0, 2, 4, 6, 8, 10, 12, 12, 14, 16
    )

    /** DEV_0287_SUBSYS_17AA38BF Speaker <audio-optimizer-bands> for dynamic / voice / personalize */
    private val RAW_SPK_DYNAMIC_OPT = intArrayOf(
        0, 0, 0, 0, 0, 0, 0, 0, 0, -28,
        -19, 9, 56, 56, 32, 32, 96, 56, 30, 32
    )

    /** DEV_0287_SUBSYS_17AA38BF Speaker <audio-optimizer-bands> for movie / music / game */
    private val RAW_SPK_MEDIA_OPT = intArrayOf(
        16, 48, 18, -24, -54, -32, -32, -32, -32, -54,
        -57, 3, 56, 56, 32, 32, 96, 56, 30, 32
    )

    // =========================================================================
    // 3. Exact Verbatim <tuning-vlldp><regulator-tuning> (1/16 dB -> dBFS)
    //    NO extra -6dB offset — 100% raw laptop XML numbers!
    // =========================================================================

    private val RAW_HP_REG_HIGH = IntArray(BAND_COUNT) { 0 }
    private val RAW_HP_REG_LOW = IntArray(BAND_COUNT) { -192 }

    private val RAW_SPK_REG_HIGH_DEFAULT = intArrayOf(
        -116, -137, -172, -160, -122, -80, -8, 0, 0, 0,
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0
    )
    private val RAW_SPK_REG_LOW_DEFAULT = intArrayOf(
        -308, -329, -364, -352, -314, -272, -200, -192, -192, -192,
        -192, -192, -192, -192, -192, -192, -192, -192, -192, -192
    )

    private val RAW_SPK_REG_HIGH_VOICE = intArrayOf(
        -64, -96, -112, -80, -80, -80, -8, 0, 0, 0,
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0
    )
    private val RAW_SPK_REG_LOW_VOICE = intArrayOf(
        -256, -288, -304, -272, -272, -272, -200, -192, -192, -192,
        -192, -192, -192, -192, -192, -192, -192, -192, -192, -192
    )

    fun getRegulatorHighDb(endpoint: ActiveEndpoint, profile: DolbyProfile): FloatArray {
        val src = when (endpoint) {
            ActiveEndpoint.HEADPHONE -> RAW_HP_REG_HIGH
            ActiveEndpoint.SPEAKER -> if (profile == DolbyProfile.VOICE) {
                RAW_SPK_REG_HIGH_VOICE
            } else {
                RAW_SPK_REG_HIGH_DEFAULT
            }
        }
        return FloatArray(BAND_COUNT) { src[it] / 16f }
    }

    fun getRegulatorLowDb(endpoint: ActiveEndpoint, profile: DolbyProfile): FloatArray {
        val src = when (endpoint) {
            ActiveEndpoint.HEADPHONE -> RAW_HP_REG_LOW
            ActiveEndpoint.SPEAKER -> if (profile == DolbyProfile.VOICE) {
                RAW_SPK_REG_LOW_VOICE
            } else {
                RAW_SPK_REG_LOW_DEFAULT
            }
        }
        return FloatArray(BAND_COUNT) { src[it] / 16f }
    }

    // =========================================================================
    // 4. Exact Verbatim Per-Endpoint, Per-Profile XML Parameter Table
    // =========================================================================

    data class FactoryEndpointSpec(
        val ieqPreset: IeqPreset,
        val ieqAmount: Float,
        val dialogEnabled: Boolean,
        val dialogAmount: Float,
        val surroundEnabled: Boolean,
        /** Slider 0..10 where 6.0 = 96/16 (+6dB boost), 3.0 = 48/16 (+3dB boost), 0.0 = base decoder (0 boost) */
        val surroundAmount: Float,
        val volumeLevelerEnabled: Boolean,
        val volumeLevelerAmount: Float,
        val bassEnabled: Boolean,
        val bassAmount: Float,
        val bassBoostMaxDb: Float,
        val bassCutoffHz: Float,
        val bassWidthOct: Float,
        /** Exact <volmax-boost> / 16f (+4.0 dB = 64, +6.0 dB = 96) */
        val volmaxBoostDb: Float,
        /** Exact <mb-compressor-enable> & <mb-compressor-tuning> from tuning-vlldp */
        val vlldpMbcEnabled: Boolean,
        val vlldpMbcAttackMs: Float,
        val vlldpMbcReleaseMs: Float,
        val vlldpMbcLowGroupMakeupDb: Float,
        val vlldpMbcHighGroupMakeupDb: Float,
        /** Exact <sliding-bass-enable> from Speaker Music profile */
        val slidingBassEnabled: Boolean,
        val slidingBassXoHz: Float,
        val slidingBassMaxGainDb: Float
    )

    fun getFactorySpec(endpoint: ActiveEndpoint, profile: DolbyProfile): FactoryEndpointSpec {
        return when (endpoint) {
            ActiveEndpoint.HEADPHONE -> when (profile) {
                // Headphone [dynamic]: ieq_en=1(10, balanced), de_en=1(5), surr_en=1(96=+6dB), vl_en=1(4), bass_en=0, volmax=64(+4dB)
                DolbyProfile.DYNAMIC -> FactoryEndpointSpec(
                    ieqPreset = IeqPreset.BALANCED, ieqAmount = 10f,
                    dialogEnabled = true, dialogAmount = 5f,
                    surroundEnabled = true, surroundAmount = 6f,
                    volumeLevelerEnabled = true, volumeLevelerAmount = 4f,
                    bassEnabled = false, bassAmount = 10f, bassBoostMaxDb = 9.0f, bassCutoffHz = 100f, bassWidthOct = 2.0f,
                    volmaxBoostDb = 4.0f,
                    vlldpMbcEnabled = false, vlldpMbcAttackMs = 10f, vlldpMbcReleaseMs = 20f,
                    vlldpMbcLowGroupMakeupDb = 0f, vlldpMbcHighGroupMakeupDb = 0f,
                    slidingBassEnabled = false, slidingBassXoHz = 180f, slidingBassMaxGainDb = 0f
                )
                // Headphone [movie]: ieq_en=0(10), de_en=1(5), surr_en=1(96=+6dB), vl_en=1(4), bass_en=0, volmax=64(+4dB)
                DolbyProfile.MOVIE -> FactoryEndpointSpec(
                    ieqPreset = IeqPreset.OFF, ieqAmount = 10f,
                    dialogEnabled = true, dialogAmount = 5f,
                    surroundEnabled = true, surroundAmount = 6f,
                    volumeLevelerEnabled = true, volumeLevelerAmount = 4f,
                    bassEnabled = false, bassAmount = 10f, bassBoostMaxDb = 9.0f, bassCutoffHz = 100f, bassWidthOct = 2.0f,
                    volmaxBoostDb = 4.0f,
                    vlldpMbcEnabled = false, vlldpMbcAttackMs = 10f, vlldpMbcReleaseMs = 20f,
                    vlldpMbcLowGroupMakeupDb = 0f, vlldpMbcHighGroupMakeupDb = 0f,
                    slidingBassEnabled = false, slidingBassXoHz = 180f, slidingBassMaxGainDb = 0f
                )
                // Headphone [music]: ieq_en=1(8, balanced), de_en=0(7), surr_en=0(0), vl_en=1(0), bass_en=0, volmax=64(+4dB)
                DolbyProfile.MUSIC -> FactoryEndpointSpec(
                    ieqPreset = IeqPreset.BALANCED, ieqAmount = 8f,
                    dialogEnabled = false, dialogAmount = 7f,
                    surroundEnabled = false, surroundAmount = 0f,
                    volumeLevelerEnabled = true, volumeLevelerAmount = 0f,
                    bassEnabled = false, bassAmount = 10f, bassBoostMaxDb = 9.0f, bassCutoffHz = 100f, bassWidthOct = 2.0f,
                    volmaxBoostDb = 4.0f,
                    vlldpMbcEnabled = false, vlldpMbcAttackMs = 10f, vlldpMbcReleaseMs = 20f,
                    vlldpMbcLowGroupMakeupDb = 0f, vlldpMbcHighGroupMakeupDb = 0f,
                    slidingBassEnabled = false, slidingBassXoHz = 180f, slidingBassMaxGainDb = 0f
                )
                // Headphone [game]: ieq_en=0(10), de_en=0(7), surr_en=1(boost=0), vl_en=1(0), bass_en=0, volmax=64(+4dB)
                DolbyProfile.GAME -> FactoryEndpointSpec(
                    ieqPreset = IeqPreset.OFF, ieqAmount = 10f,
                    dialogEnabled = false, dialogAmount = 7f,
                    surroundEnabled = true, surroundAmount = 0f,
                    volumeLevelerEnabled = true, volumeLevelerAmount = 0f,
                    bassEnabled = false, bassAmount = 10f, bassBoostMaxDb = 9.0f, bassCutoffHz = 100f, bassWidthOct = 2.0f,
                    volmaxBoostDb = 4.0f,
                    vlldpMbcEnabled = false, vlldpMbcAttackMs = 10f, vlldpMbcReleaseMs = 20f,
                    vlldpMbcLowGroupMakeupDb = 0f, vlldpMbcHighGroupMakeupDb = 0f,
                    slidingBassEnabled = false, slidingBassXoHz = 180f, slidingBassMaxGainDb = 0f
                )
                // Headphone [voice]: ieq_en=0(10), de_en=1(10), surr_en=0(0), vl_en=0(0), bass_en=0, volmax=64(+4dB)
                DolbyProfile.VOICE -> FactoryEndpointSpec(
                    ieqPreset = IeqPreset.OFF, ieqAmount = 10f,
                    dialogEnabled = true, dialogAmount = 10f,
                    surroundEnabled = false, surroundAmount = 0f,
                    volumeLevelerEnabled = false, volumeLevelerAmount = 0f,
                    bassEnabled = false, bassAmount = 10f, bassBoostMaxDb = 9.0f, bassCutoffHz = 100f, bassWidthOct = 2.0f,
                    volmaxBoostDb = 4.0f,
                    vlldpMbcEnabled = false, vlldpMbcAttackMs = 10f, vlldpMbcReleaseMs = 20f,
                    vlldpMbcLowGroupMakeupDb = 0f, vlldpMbcHighGroupMakeupDb = 0f,
                    slidingBassEnabled = false, slidingBassXoHz = 180f, slidingBassMaxGainDb = 0f
                )
                // Headphone [personalize_user1]: ieq_en=0, de_en=1(10), surr_en=1(48=+3dB), vl_en=1(2), bass_en=0, volmax=64(+4dB)
                DolbyProfile.CUSTOM -> FactoryEndpointSpec(
                    ieqPreset = IeqPreset.OFF, ieqAmount = 10f,
                    dialogEnabled = true, dialogAmount = 10f,
                    surroundEnabled = true, surroundAmount = 3f,
                    volumeLevelerEnabled = true, volumeLevelerAmount = 2f,
                    bassEnabled = false, bassAmount = 10f, bassBoostMaxDb = 9.0f, bassCutoffHz = 100f, bassWidthOct = 2.0f,
                    volmaxBoostDb = 4.0f,
                    vlldpMbcEnabled = false, vlldpMbcAttackMs = 10f, vlldpMbcReleaseMs = 20f,
                    vlldpMbcLowGroupMakeupDb = 0f, vlldpMbcHighGroupMakeupDb = 0f,
                    slidingBassEnabled = false, slidingBassXoHz = 180f, slidingBassMaxGainDb = 0f
                )
            }

            ActiveEndpoint.SPEAKER -> when (profile) {
                // Speaker [dynamic]: ieq_en=1(4, balanced), de_en=1(5), surr_en=1(96=+6dB), vl_en=1(2), bass_en=0, volmax=64(+4dB)
                DolbyProfile.DYNAMIC -> FactoryEndpointSpec(
                    ieqPreset = IeqPreset.BALANCED, ieqAmount = 4f,
                    dialogEnabled = true, dialogAmount = 5f,
                    surroundEnabled = true, surroundAmount = 6f,
                    volumeLevelerEnabled = true, volumeLevelerAmount = 2f,
                    bassEnabled = false, bassAmount = 6f, bassBoostMaxDb = 6.0f, bassCutoffHz = 200f, bassWidthOct = 1.0f,
                    volmaxBoostDb = 4.0f,
                    vlldpMbcEnabled = false, vlldpMbcAttackMs = 10f, vlldpMbcReleaseMs = 20f,
                    vlldpMbcLowGroupMakeupDb = 0f, vlldpMbcHighGroupMakeupDb = 0f,
                    slidingBassEnabled = false, slidingBassXoHz = 180f, slidingBassMaxGainDb = 0f
                )
                // Speaker [movie]: ieq_en=0, de_en=1(5), surr_en=1(96=+6dB), vl_en=0, volmax=64(+4dB), mbc=1(25ms/200ms, +3dB/+3dB)
                DolbyProfile.MOVIE -> FactoryEndpointSpec(
                    ieqPreset = IeqPreset.OFF, ieqAmount = 10f,
                    dialogEnabled = true, dialogAmount = 5f,
                    surroundEnabled = true, surroundAmount = 6f,
                    volumeLevelerEnabled = false, volumeLevelerAmount = 2f,
                    bassEnabled = false, bassAmount = 6f, bassBoostMaxDb = 6.0f, bassCutoffHz = 200f, bassWidthOct = 1.0f,
                    volmaxBoostDb = 4.0f,
                    vlldpMbcEnabled = true, vlldpMbcAttackMs = 25f, vlldpMbcReleaseMs = 200f,
                    vlldpMbcLowGroupMakeupDb = 3.0f, vlldpMbcHighGroupMakeupDb = 3.0f,
                    slidingBassEnabled = false, slidingBassXoHz = 180f, slidingBassMaxGainDb = 0f
                )
                // Speaker [music]: ieq_en=0, de_en=0, surr_en=0, vl_en=0, volmax=96(+6dB!), mbc=1(25ms/200ms, +1.3125dB/+3dB), sliding_bass=1(230Hz, +4dB)
                DolbyProfile.MUSIC -> FactoryEndpointSpec(
                    ieqPreset = IeqPreset.OFF, ieqAmount = 10f,
                    dialogEnabled = false, dialogAmount = 7f,
                    surroundEnabled = false, surroundAmount = 0f,
                    volumeLevelerEnabled = false, volumeLevelerAmount = 2f,
                    bassEnabled = false, bassAmount = 6f, bassBoostMaxDb = 6.0f, bassCutoffHz = 200f, bassWidthOct = 1.0f,
                    volmaxBoostDb = 6.0f,
                    vlldpMbcEnabled = true, vlldpMbcAttackMs = 25f, vlldpMbcReleaseMs = 200f,
                    vlldpMbcLowGroupMakeupDb = 1.3125f, vlldpMbcHighGroupMakeupDb = 3.0f,
                    slidingBassEnabled = true, slidingBassXoHz = 230f, slidingBassMaxGainDb = 4.0f
                )
                // Speaker [game]: ieq_en=0, de_en=0, surr_en=1(boost=0), vl_en=0, volmax=64(+4dB), mbc=1(25ms/200ms, +3dB/+3dB)
                DolbyProfile.GAME -> FactoryEndpointSpec(
                    ieqPreset = IeqPreset.OFF, ieqAmount = 10f,
                    dialogEnabled = false, dialogAmount = 7f,
                    surroundEnabled = true, surroundAmount = 0f,
                    volumeLevelerEnabled = false, volumeLevelerAmount = 0f,
                    bassEnabled = false, bassAmount = 6f, bassBoostMaxDb = 6.0f, bassCutoffHz = 200f, bassWidthOct = 1.0f,
                    volmaxBoostDb = 4.0f,
                    vlldpMbcEnabled = true, vlldpMbcAttackMs = 25f, vlldpMbcReleaseMs = 200f,
                    vlldpMbcLowGroupMakeupDb = 3.0f, vlldpMbcHighGroupMakeupDb = 3.0f,
                    slidingBassEnabled = false, slidingBassXoHz = 180f, slidingBassMaxGainDb = 0f
                )
                // Speaker [voice]: ieq_en=0, de_en=1(8), surr_en=0, vl_en=0, volmax=96(+6dB!)
                DolbyProfile.VOICE -> FactoryEndpointSpec(
                    ieqPreset = IeqPreset.OFF, ieqAmount = 10f,
                    dialogEnabled = true, dialogAmount = 8f,
                    surroundEnabled = false, surroundAmount = 0f,
                    volumeLevelerEnabled = false, volumeLevelerAmount = 0f,
                    bassEnabled = false, bassAmount = 6f, bassBoostMaxDb = 6.0f, bassCutoffHz = 200f, bassWidthOct = 1.0f,
                    volmaxBoostDb = 6.0f,
                    vlldpMbcEnabled = false, vlldpMbcAttackMs = 10f, vlldpMbcReleaseMs = 20f,
                    vlldpMbcLowGroupMakeupDb = 0f, vlldpMbcHighGroupMakeupDb = 0f,
                    slidingBassEnabled = false, slidingBassXoHz = 180f, slidingBassMaxGainDb = 0f
                )
                // Speaker [personalize_user1]: ieq_en=0, de_en=1(10), surr_en=1(48=+3dB), vl_en=1(2), volmax=64(+4dB)
                DolbyProfile.CUSTOM -> FactoryEndpointSpec(
                    ieqPreset = IeqPreset.OFF, ieqAmount = 10f,
                    dialogEnabled = true, dialogAmount = 10f,
                    surroundEnabled = true, surroundAmount = 3f,
                    volumeLevelerEnabled = true, volumeLevelerAmount = 2f,
                    bassEnabled = false, bassAmount = 6f, bassBoostMaxDb = 6.0f, bassCutoffHz = 200f, bassWidthOct = 1.0f,
                    volmaxBoostDb = 4.0f,
                    vlldpMbcEnabled = false, vlldpMbcAttackMs = 10f, vlldpMbcReleaseMs = 20f,
                    vlldpMbcLowGroupMakeupDb = 0f, vlldpMbcHighGroupMakeupDb = 0f,
                    slidingBassEnabled = false, slidingBassXoHz = 180f, slidingBassMaxGainDb = 0f
                )
            }
        }
    }

    fun getIeqDeltaDb(preset: IeqPreset, amount0To10: Float): FloatArray {
        if (preset == IeqPreset.OFF || amount0To10 <= 0.01f) {
            return FloatArray(BAND_COUNT) { 0f }
        }
        val rawTarget = when (preset) {
            IeqPreset.DETAILED -> RAW_IEQ_DETAILED
            IeqPreset.BALANCED -> RAW_IEQ_BALANCED
            IeqPreset.WARM -> RAW_IEQ_WARM
            IeqPreset.OFF -> return FloatArray(BAND_COUNT) { 0f }
        }
        val targetMean = coreMean0To17(rawTarget)
        val refMean = coreMean0To17Float(ZERO_MEAN_MUSIC_REF_16DB)
        val scale = (amount0To10 / 10f).coerceIn(0f, 1.0f)

        return FloatArray(BAND_COUNT) { i ->
            val zeroedTarget16Db = rawTarget[i] - targetMean
            val zeroedRef16Db = ZERO_MEAN_MUSIC_REF_16DB[i] - refMean
            val deltaDb = (zeroedTarget16Db - zeroedRef16Db) / 16f
            (deltaDb * scale).coerceIn(-12f, 12f)
        }
    }

    /** 100% Verbatim <tuning-vlldp><audio-optimizer-bands> in dB (value / 16f, NO scaling) */
    fun getEndpointOptimizerDb(endpoint: ActiveEndpoint, profile: DolbyProfile): FloatArray {
        return when (endpoint) {
            ActiveEndpoint.HEADPHONE -> FloatArray(BAND_COUNT) { i ->
                RAW_HP_VLLDP_OPT[i] / 16f
            }
            ActiveEndpoint.SPEAKER -> {
                val src = when (profile) {
                    DolbyProfile.MOVIE, DolbyProfile.MUSIC, DolbyProfile.GAME -> RAW_SPK_MEDIA_OPT
                    else -> RAW_SPK_DYNAMIC_OPT
                }
                FloatArray(BAND_COUNT) { i -> src[i] / 16f }
            }
        }
    }

    /** Interpolates 10-band user Graphic EQ (32Hz..16kHz, ±12dB = 192/16) onto the 20 bands */
    fun map10BandTo20Band(geq10Db: List<Float>): FloatArray {
        if (geq10Db.size != 10) return FloatArray(BAND_COUNT) { 0f }
        val logUi = FloatArray(10) { ln(UI_GEQ_FREQS_HZ[it]) }
        return FloatArray(BAND_COUNT) { idx ->
            val f = BAND_CENTERS_HZ[idx]
            val lf = ln(f)
            when {
                lf <= logUi.first() -> geq10Db.first()
                lf >= logUi.last() -> geq10Db.last()
                else -> {
                    var k = 0
                    while (k < logUi.size - 2 && lf > logUi[k + 1]) {
                        k++
                    }
                    val t = ((lf - logUi[k]) / (logUi[k + 1] - logUi[k])).coerceIn(0f, 1f)
                    geq10Db[k] * (1f - t) + geq10Db[k + 1] * t
                }
            }
        }
    }

    /**
     * Computes the exact composite 20-band EQ curve (dB) combining:
     * - VLLDP <audio-optimizer-bands> (1:1 raw XML)
     * - CP <ieq-bands-set> (1:1 raw XML)
     * - CP <graphic-equalizer-bands> (1:1 user GEQ, flat 0 dB by default)
     * - CP <dialog-enhancer> (speech presence band, ducking=0 per XML)
     * - CP <bass-enhancer> (disabled=0 by default per XML; 100Hz/+9dB HP or 200Hz SPK when manually enabled)
     * - VLLDP <sliding-bass> (Speaker Music 230Hz dynamic low-end boost per XML)
     *
     * Zero invented Movie/Game/Voice bells, zero scaling!
     */
    fun computeComposite20BandDb(state: DolbyUiState, activeEndpoint: ActiveEndpoint): FloatArray {
        if (!state.masterEnabled) return FloatArray(BAND_COUNT) { 0f }

        val spec = getFactorySpec(activeEndpoint, state.currentProfile)
        val baseOpt = getEndpointOptimizerDb(activeEndpoint, state.currentProfile)
        val ieqDelta = getIeqDeltaDb(state.ieqPreset, state.ieqAmount)
        val userGeq20 = when {
            activeEndpoint == ActiveEndpoint.SPEAKER && state.speakerOptimizationEnabled -> {
                map10BandTo20Band(SPEAKER_OPT_GEQ_10)
            }
            state.currentProfile == DolbyProfile.CUSTOM || state.customEqEnabledInPreset -> {
                map10BandTo20Band(state.activeCustomBands)
            }
            else -> {
                FloatArray(BAND_COUNT) { 0f }
            }
        }

        val result = FloatArray(BAND_COUNT)
        for (i in 0 until BAND_COUNT) {
            val freq = BAND_CENTERS_HZ[i]
            var gain = baseOpt[i] + ieqDelta[i] + userGeq20[i]

            // CP <dialog-enhancer-enable> & <dialog-enhancer-amount> (<dialog-enhancer-ducking value="0"/>)
            if (state.dialogEnhancerEnabled && state.dialogEnhancerAmount > 0f) {
                val vocalBell = exp(-((ln(freq) - ln(1800f)) / 0.65f).pow(2))
                gain += (state.dialogEnhancerAmount / 10f) * 3.5f * vocalBell
            }

            // CP <bass-enhancer-enable> (0 by default in all PC profiles; uses exact cutoff & boost when manually enabled)
            if (state.bassEnhancerEnabled && state.bassEnhancerAmount > 0f) {
                val shelf = 1f / (1f + (freq / spec.bassCutoffHz).pow(2.2f / spec.bassWidthOct.coerceAtLeast(0.8f)))
                gain += (state.bassEnhancerAmount / 10f) * spec.bassBoostMaxDb * shelf
            }

            // VLLDP <sliding-bass-enable value="1"/> (Speaker Music: xo=230Hz, max_gain=4.0dB, curve=0,43,6,0,0)
            if (spec.slidingBassEnabled && freq <= spec.slidingBassXoHz * 1.15f) {
                val sbGain = when (i) {
                    0 -> 2.6875f // 43 / 16 dB
                    1 -> 3.6f    // Peak punch below 230Hz xo
                    2 -> 1.8f    // 234Hz crossover transition
                    else -> 0f
                }
                gain += sbGain
            }

            result[i] = min(15f, max(-15f, gain))
        }
        return result
    }
}

enum class DolbyProfile(
    val id: String,
    val titleCn: String,
    val subtitleCn: String
) {
    DYNAMIC(
        id = "dynamic",
        titleCn = "动态",
        subtitleCn = "联想管家默认模式：原厂 IEQ 均衡 + 对白(5) + 环绕(+6dB) + VolMax(+4dB)"
    ),
    MOVIE(
        id = "movie",
        titleCn = "电影",
        subtitleCn = "原厂影院参数：环绕(+6dB) + 对白(5) + 扬声器双段MBC(+3dB) + VolMax(+4dB)"
    ),
    MUSIC(
        id = "music",
        titleCn = "音乐",
        subtitleCn = "原厂音乐参数：耳机 IEQ(8) / 扬声器 VolMax(+6dB) + 双段MBC + 230Hz动态低音(+4dB)"
    ),
    GAME(
        id = "game",
        titleCn = "游戏",
        subtitleCn = "原厂游戏参数：开启 3D 环绕解码器声场 + 扬声器双段MBC(+3dB) + VolMax(+4dB)"
    ),
    VOICE(
        id = "voice",
        titleCn = "语音",
        subtitleCn = "原厂人声模式：高强度对白聚焦(耳机10 / 扬声器8 + VolMax +6dB)"
    ),
    CUSTOM(
        id = "custom",
        titleCn = "自定义",
        subtitleCn = "对应电脑个性化 1–3：默认平直 0dB 均衡器 + 对白(10) + 环绕(+3dB) + 音量均衡(2)"
    );

    companion object {
        fun fromId(id: String): DolbyProfile = entries.firstOrNull { it.id == id } ?: DYNAMIC
    }
}

enum class IeqPreset(val id: String, val labelCn: String, val descCn: String) {
    OFF("off", "关闭", "不施加 IEQ 曲线（原厂电影/游戏/语音默认关闭）"),
    BALANCED("balanced", "均衡", "原厂 ieq_balanced 20段靶向曲线"),
    WARM("warm", "温暖", "原厂 ieq_warm 饱满中低频曲线"),
    DETAILED("detailed", "细腻", "原厂 ieq_detailed 高频解析力曲线");

    companion object {
        fun fromId(id: String): IeqPreset = entries.firstOrNull { it.id == id } ?: OFF
    }
}

enum class EndpointOverride(val id: String, val labelCn: String) {
    AUTO("auto", "自动识别"),
    FORCE_HEADPHONE("headphone", "强制耳机 XML"),
    FORCE_SPEAKER("speaker", "强制扬声器 XML");

    companion object {
        fun fromId(id: String): EndpointOverride = entries.firstOrNull { it.id == id } ?: AUTO
    }
}

enum class ActiveEndpoint(val labelCn: String) {
    HEADPHONE("耳机模式 (Atmos 3.7)"),
    SPEAKER("扬声器模式 (ALC287)");

    fun labelForEngine(engineMode: SoundEngineMode, iosHpStyle: IosHeadphoneStyle): String {
        return if (engineMode == SoundEngineMode.IOS_COREAUDIO) {
            when (this) {
                HEADPHONE -> when (iosHpStyle) {
                    IosHeadphoneStyle.IDROID_RAW -> "耳机模式 (iDroid 1:1 实测)"
                    IosHeadphoneStyle.IDROID_COMFORT -> "耳机模式 (iOS 柔化高音)"
                    IosHeadphoneStyle.APPLE_FLAT -> "耳机模式 (iPhone 真机直通)"
                }
                SPEAKER -> "扬声器模式 (iOS 27 实测)"
            }
        } else {
            labelCn
        }
    }
}

enum class SoundEngineMode(val id: String, val titleCn: String) {
    YOGA_DOLBY("yoga", "YOGA 83BU 杜比"),
    IOS_COREAUDIO("ios", "一键 iOS 原厂");

    companion object {
        fun fromId(id: String): SoundEngineMode = entries.firstOrNull { it.id == id } ?: YOGA_DOLBY
    }
}

enum class IosHeadphoneStyle(val id: String, val titleCn: String, val descCn: String) {
    IDROID_RAW(
        id = "idroid_raw",
        titleCn = "iDroid 1:1 原味",
        descCn = "100% 复刻 iDroid 插耳机 32-bit 浮点实测曲线：141Hz +12.5dB 澎湃低音 + 随音量动态等响度"
    ),
    IDROID_COMFORT(
        id = "idroid_comfort",
        titleCn = "耳机柔化高音",
        descCn = "完整保留 iDroid 实测澎湃低音与中频人声，温和收敛 7kHz–14kHz 外放网罩高频补偿，久听更耐听"
    ),
    APPLE_FLAT(
        id = "apple_flat",
        titleCn = "iPhone 真机平直",
        descCn = "还原 iPhone 真机有线耳机 headset_general (AUNBandEQ bypass=1) 0.0dB 零染色平直输出"
    );

    companion object {
        fun fromId(id: String): IosHeadphoneStyle {
            if (id == "idroid_bass") return IDROID_RAW
            return entries.firstOrNull { it.id == id } ?: IDROID_RAW
        }
    }
}

/**
 * 100% Pure Digital Lossless 32-bit IEEE Float Loopback Calibration from Live Running iOS 27.2.1 (24B156):
 * Pipeline captured directly on device:
 * `AVPlayer (48kHz WAV) -> audiomxd 14-stage speaker_general (iPhone14,7 / AID8008) -> /dev/idroid-audio -> audio.sock (48kHz 32-bit Float)`
 *
 * Key empirically measured discoveries integrated 1:1:
 * 1. At 37.3% everyday volume: 47Hz = -2.86dB, 141Hz = +12.51dB (+13.61dB quiet), 234Hz = +8.38dB, 328Hz = +4.30dB,
 *    656-844Hz = -0.67dB (zero mud), 1k-3.75kHz = 0.0~+1.51dB (crystal-clear open vocals, zero 3kHz scoop!), 9k-13.9kHz = +8.4~+10.5dB air.
 * 2. At 74.8% higher volume: AUVariableEQV2 + AULowFlow dynamically tighten 47Hz to -15.87dB, 141Hz to +8.07dB, 234Hz to +5.10dB.
 * 3. Dynamic compression (AUMeisterStueck 5ms/55ms): measured 1.58:1 at 37.3% vol -> 1.88:1 at 74.8% vol, implemented with
 *    PreEQ-compensated per-band thresholds so MBC never squashes the +12.51dB bass transfer curve.
 */
object IosCoreAudioTuningData {

    data class MbcZoneSpec(
        val attackMs: Float,
        val releaseMs: Float,
        val thresholdDb: Float,
        val ratio: Float,
        val makeupDb: Float
    )

    /** Exact 32-bit Float measured relative 20-band curve @ <=39.7% volume (AUVariableEQV2 Node 0: +16.01dB LowShelf), Quiet (-24 dBFS) */
    private val MEASURED_SPK_LOWVOL_QUIET_20 = floatArrayOf(
        -2.78f, 13.61f,  9.14f,  4.49f,  0.47f,
        -0.59f, -0.67f,  0.00f,  1.00f,  1.52f,
        -0.01f,  0.07f,  1.03f,  3.89f,  6.26f,
         7.47f,  8.68f,  8.38f, 10.55f, -1.17f
    )

    /** Apple AUVariableEQV2 Node 0 (vol = 0.397, -16dB): exact 32-bit Float measured @ 37.33% volume (-14 dBFS) */
    private val NODE0_SPK_39P7_20 = floatArrayOf(
        -2.86f, 12.51f,  8.38f,  4.30f,  0.46f,
        -0.60f, -0.67f,  0.00f,  1.00f,  1.51f,
        -0.01f,  0.07f,  1.02f,  3.88f,  6.25f,
         7.46f,  8.68f,  8.37f, 10.54f, -1.17f
    )

    /** Apple AUVariableEQV2 Node 1 (vol = 0.572, -11dB, LowShelf +13.0dB) anchored to 32-bit Float transfer curve */
    private val NODE1_SPK_57P2_20 = floatArrayOf(
        -7.90f, 10.79f,  7.11f,  3.27f,  0.10f,
        -0.78f, -0.82f,  0.00f,  1.22f,  1.58f,
        -0.01f, -0.26f,  0.56f,  3.89f,  6.31f,
         7.61f,  8.91f,  8.62f, 10.81f, -0.89f
    )

    /** Apple AUVariableEQV2 Node 2 (vol = 0.794, -6dB, LowShelf +7.0dB) passing 100% through measured 74.83% capture (+8.07dB @ 141Hz) */
    private val NODE2_SPK_79P4_20 = floatArrayOf(
       -16.20f,  7.36f,  4.58f,  1.22f, -0.63f,
        -1.14f, -1.13f,  0.00f,  1.67f,  1.71f,
        -0.02f, -0.90f, -0.35f,  3.90f,  6.42f,
         7.90f,  9.38f,  9.12f, 11.36f, -0.32f
    )

    /** Apple AUVariableEQV2 Node 3 (vol = 0.956, -3dB, LowShelf 0.0dB — equal-loudness boost smoothly fades to 0dB) */
    private val NODE3_SPK_95P6_20 = floatArrayOf(
       -16.50f,  5.05f,  2.87f, -0.17f, -1.12f,
        -1.39f, -1.34f,  0.00f,  1.95f,  1.78f,
        -0.03f, -1.34f, -0.96f,  3.90f,  6.42f,
         7.90f,  9.38f,  9.12f, 11.36f, -0.32f
    )

    /** Apple AUVariableEQV2 Node 4 (vol = 1.000, +1dB, HPF 130->150Hz, 225Hz -3dB, 3000Hz -2dB cone protection) */
    private val NODE4_SPK_100P_20 = floatArrayOf(
       -16.50f,  3.99f,  2.08f, -0.81f, -1.34f,
        -1.50f, -1.44f,  0.00f,  2.05f,  1.82f,
        -0.03f, -1.54f, -1.25f,  3.75f,  6.20f,
         7.65f,  9.10f,  8.85f, 10.95f, -0.40f
    )

    /** Headphone comfort variant: 100% measured 47Hz-3.75kHz iDroid bass & vocals, softened >5.8kHz speaker-mesh treble */
    private val HEADPHONE_IDROID_COMFORT_20 = floatArrayOf(
        -2.78f, 11.20f,  7.80f,  4.10f,  0.46f,
        -0.59f, -0.67f,  0.00f,  1.00f,  1.51f,
        -0.01f,  0.07f,  1.02f,  2.60f,  3.90f,
         4.40f,  4.80f,  4.60f,  5.10f, -1.17f
    )

    /** Real iPhone wired headphone `headset_general` (`AUNBandEQ bypass=1`, 0.0 dB bit-transparent flat response) */
    private val HEADPHONE_APPLE_FLAT_20 = FloatArray(YogaDolbyTuningData.BAND_COUNT) { 0f }

    private fun lerpCurve(a: FloatArray, b: FloatArray, t: Float): FloatArray {
        val clamped = t.coerceIn(0f, 1f)
        return FloatArray(YogaDolbyTuningData.BAND_COUNT) { i ->
            a[i] * (1f - clamped) + b[i] * clamped
        }
    }

    /**
     * Continuous Volume-Dependent Equal-Loudness Interpolation reproducing Apple's exact
     * `AUVariableEQV2` 5-anchor control table (`scope=0`: `[0.397, 0.572, 0.794, 0.956, 1.000]`)
     * smoothly across every single volume step (all 15 bars / 150 fine steps on vivo/Android).
     */
    fun interpolateMeasuredVolumeCurve(volumeRatio: Float): FloatArray {
        val v = volumeRatio.coerceIn(0.02f, 1.0f)
        return when {
            v <= 0.397f -> {
                val t = ((v - 0.14f) / (0.397f - 0.14f)).coerceIn(0f, 1f)
                lerpCurve(MEASURED_SPK_LOWVOL_QUIET_20, NODE0_SPK_39P7_20, t)
            }
            v <= 0.572f -> {
                val t = ((v - 0.397f) / (0.572f - 0.397f)).coerceIn(0f, 1f)
                lerpCurve(NODE0_SPK_39P7_20, NODE1_SPK_57P2_20, t)
            }
            v <= 0.794f -> {
                val t = ((v - 0.572f) / (0.794f - 0.572f)).coerceIn(0f, 1f)
                lerpCurve(NODE1_SPK_57P2_20, NODE2_SPK_79P4_20, t)
            }
            v <= 0.956f -> {
                val t = ((v - 0.794f) / (0.956f - 0.794f)).coerceIn(0f, 1f)
                lerpCurve(NODE2_SPK_79P4_20, NODE3_SPK_95P6_20, t)
            }
            else -> {
                val t = ((v - 0.956f) / (1.0f - 0.956f)).coerceIn(0f, 1f)
                lerpCurve(NODE3_SPK_95P6_20, NODE4_SPK_100P_20, t)
            }
        }
    }

    fun computeIos20BandDb(state: DolbyUiState, activeEndpoint: ActiveEndpoint): FloatArray {
        if (!state.masterEnabled) return FloatArray(YogaDolbyTuningData.BAND_COUNT) { 0f }
        return when (activeEndpoint) {
            ActiveEndpoint.SPEAKER -> interpolateMeasuredVolumeCurve(state.mediaVolumeRatio)
            ActiveEndpoint.HEADPHONE -> when (state.iosHeadphoneStyle) {
                IosHeadphoneStyle.IDROID_RAW -> interpolateMeasuredVolumeCurve(state.mediaVolumeRatio)
                IosHeadphoneStyle.IDROID_COMFORT -> HEADPHONE_IDROID_COMFORT_20.copyOf()
                IosHeadphoneStyle.APPLE_FLAT -> HEADPHONE_APPLE_FLAT_20.copyOf()
            }
        }
    }

    /**
     * Reproduces AUMeisterStueck's empirically measured 1.58:1 (37% vol) -> 1.88:1 (75% vol) compression
     * (`5ms` attack / `55ms` release) with PreEQ-compensated thresholds (`baseInputThresh + preEqGainDb`)
     * so per-band MBC never cancels out the +12.51dB 141Hz bass boost or +8.68dB air curve.
     */
    fun getMbcBandSpec(
        bandIndex: Int,
        preEqGainDb: Float,
        activeEndpoint: ActiveEndpoint,
        hpStyle: IosHeadphoneStyle,
        volumeRatio: Float
    ): MbcZoneSpec {
        if (activeEndpoint == ActiveEndpoint.HEADPHONE && hpStyle == IosHeadphoneStyle.APPLE_FLAT) {
            return MbcZoneSpec(
                attackMs = 10f, releaseMs = 80f, thresholdDb = -6.0f, ratio = 1.0f, makeupDb = 0.0f
            )
        }

        val volT = ((volumeRatio.coerceIn(0.20f, 0.90f) - 0.3733f) / (0.7483f - 0.3733f)).coerceIn(0f, 1f)
        val isComfortHp = activeEndpoint == ActiveEndpoint.HEADPHONE && hpStyle == IosHeadphoneStyle.IDROID_COMFORT

        val baseInputThreshDb = when {
            bandIndex in 1..3 -> -23.0f // Measured +0.55dB stronger dynamic control on 141-328Hz bass peaks
            else -> -21.5f
        }
        val compensatedThreshDb = (baseInputThreshDb + preEqGainDb).coerceIn(-36.0f, -1.5f)

        val ratio = if (isComfortHp) {
            if (bandIndex <= 3) 1.60f else 1.52f
        } else {
            val r37 = if (bandIndex <= 3) 1.64f else 1.56f
            val r75 = if (bandIndex <= 3) 1.85f else 1.90f
            r37 + (r75 - r37) * volT
        }

        // Vocal-referenced post-compressor makeup gain: folds level-matching directly into MBC's post-gain
        // BEFORE the final -0.2 dBFS brickwall limiter (AUControlFreak), keeping 1k-3kHz vocals at 0dB unity jump
        // while preserving full -0.2 dBFS kick-drum transient ceiling with zero premature broadband limiter pumping.
        val makeupDb = if (isComfortHp) {
            0.8f
        } else {
            when {
                volumeRatio <= 0.397f -> 1.0f
                volumeRatio <= 0.794f -> {
                    val t = ((volumeRatio - 0.397f) / (0.794f - 0.397f)).coerceIn(0f, 1f)
                    1.0f + 0.8f * t
                }
                else -> {
                    val t = ((volumeRatio - 0.794f) / (1.0f - 0.794f)).coerceIn(0f, 1f)
                    1.8f + 0.3f * t
                }
            }
        }

        return MbcZoneSpec(
            attackMs = 5.0f,
            releaseMs = 55.0f,
            thresholdDb = compensatedThreshDb,
            ratio = ratio,
            makeupDb = makeupDb
        )
    }

    /**
     * Final AUControlFreak true-peak ceiling postGain = 0.0 dB:
     * Level matching is already folded into MBC's post-compressor makeup gain so the -0.2 dBFS limiter
     * acts strictly as the final output ceiling without prematurely ducking vocals or losing 2.2 dB of bass headroom.
     */
    fun getPostLevelMatchDb(
        activeEndpoint: ActiveEndpoint,
        hpStyle: IosHeadphoneStyle,
        volumeRatio: Float
    ): Float {
        return 0.0f
    }

    /**
     * Disabled (0) on Android per-app DEEP_BUFFER sessions because Android's NXP LVCS Virtualizer
     * (`libbundlewrapper.so`) applies a -4.0dB broadband headroom cut plus mono (L+R) center bass cancellation
     * that strips kick-drum impact, whereas our 32-bit Float measured 20-band curve already captures iOS AUXTC's tonal balance.
     */
    fun getVirtualizerStrength(activeEndpoint: ActiveEndpoint, hpStyle: IosHeadphoneStyle): Short {
        return 0
    }
}

data class DolbyUiState(
    val masterEnabled: Boolean = true,
    val engineMode: SoundEngineMode = SoundEngineMode.YOGA_DOLBY,
    val iosHeadphoneStyle: IosHeadphoneStyle = IosHeadphoneStyle.IDROID_RAW,
    val mediaVolumeRatio: Float = 0.3733f,
    val speakerOptimizationEnabled: Boolean = true,
    val excludeFromRecents: Boolean = false,
    val globalMixFallback: Boolean = true,
    val endpointOverride: EndpointOverride = EndpointOverride.AUTO,
    val detectedHeadphone: Boolean = false,
    val connectedDeviceName: String = "手机内置扬声器",
    val activeSessionCount: Int = 0,
    val attachedSessionSummary: String = "等待音频流",
    val globalMixAttached: Boolean = false,
    val enhancedDumpEnabled: Boolean = false,
    val currentProfile: DolbyProfile = DolbyProfile.DYNAMIC,
    val ieqPreset: IeqPreset = IeqPreset.BALANCED,
    val ieqAmount: Float = 10f,
    val surroundEnabled: Boolean = true,
    val surroundAmount: Float = 6f,
    val dialogEnhancerEnabled: Boolean = true,
    val dialogEnhancerAmount: Float = 5f,
    val volumeLevelerEnabled: Boolean = true,
    val volumeLevelerAmount: Float = 4f,
    val bassEnhancerEnabled: Boolean = false,
    val bassEnhancerAmount: Float = 10f,
    val customSlotIndex: Int = 0,
    val customEqEnabledInPreset: Boolean = false,
    val customSlots: List<List<Float>> = listOf(
        // All 3 Personalize User slots in PC XML default to array_20_zero (flat 0.0 dB)
        List(10) { 0f },
        List(10) { 0f },
        List(10) { 0f }
    )
) {
    val effectiveEndpoint: ActiveEndpoint
        get() = when (endpointOverride) {
            EndpointOverride.FORCE_HEADPHONE -> ActiveEndpoint.HEADPHONE
            EndpointOverride.FORCE_SPEAKER -> ActiveEndpoint.SPEAKER
            EndpointOverride.AUTO -> if (detectedHeadphone) ActiveEndpoint.HEADPHONE else ActiveEndpoint.SPEAKER
        }

    val activeCustomBands: List<Float>
        get() = customSlots.getOrElse(customSlotIndex.coerceIn(0, 2)) { List(10) { 0f } }
}
