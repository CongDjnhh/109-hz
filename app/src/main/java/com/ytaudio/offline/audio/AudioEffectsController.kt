package com.ytaudio.offline.audio

import android.content.Context
import android.media.audiofx.BassBoost
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.pow
import kotlin.math.roundToInt

enum class EqPreset(val id: String, val label: String, val bandPercents: List<Int>) {
    FLAT("flat", "Pure Direct", listOf(0, 0, 0, 0, 0)),
    BASS_BOOST("bass", "Warm Bass", listOf(45, 30, 5, 0, 10)),
    VOCAL("vocal", "Vocal Clarity", listOf(-15, 5, 40, 35, 10)),
    ACOUSTIC("acoustic", "Acoustic", listOf(20, 15, 10, 20, 25)),
    ELECTRONIC("electronic", "Studio Club", listOf(45, 25, -5, 20, 35)),
    CUSTOM("custom", "Tùy chỉnh", listOf(0, 0, 0, 0, 0))
}

data class EqBandState(
    val index: Int,
    val centerFreqHz: Int,
    val levelMb: Int,
    val minMb: Int,
    val maxMb: Int
)

data class DspState(
    val enabled: Boolean = false,
    val presetId: String = EqPreset.FLAT.id,
    val bassStrength: Int = 0,
    val loudnessGainMb: Int = 0,
    val bands: List<EqBandState> = defaultDisplayBands()
)

private fun defaultDisplayBands(): List<EqBandState> {
    val freqs = listOf(60, 230, 910, 3600, 14000)
    return freqs.mapIndexed { idx, hz ->
        EqBandState(index = idx, centerFreqHz = hz, levelMb = 0, minMb = -1200, maxMb = 1200)
    }
}

/**
 * Pure-Direct-by-default hardware DSP controller.
 * - Keeps Android AudioEffect chain completely unattached when disabled (zero resampling/clipping).
 * - When enabled, applies soft-limiter protection (API 28+ DynamicsProcessing) and calculates
 *   safe preamp headroom attenuation so positive EQ/Bass/Loudness boosts never hard-clip.
 */
class AudioEffectsController(context: Context) {

    private val prefs = context.getSharedPreferences("yt_dsp_prefs", Context.MODE_PRIVATE)
    private var equalizer: Equalizer? = null
    private var bassBoost: BassBoost? = null
    private var loudness: LoudnessEnhancer? = null
    private var limiter: DynamicsProcessing? = null
    private var currentSessionId: Int = 0

    private val _state = MutableStateFlow(loadPersistedState())
    val state: StateFlow<DspState> = _state.asStateFlow()

    var onRecommendedVolumeScaleChanged: ((Float) -> Unit)? = null

    private fun loadPersistedState(): DspState {
        // Default OFF (Pure Direct) to avoid Android OEM AudioEffect clipping/crackle
        val enabled = prefs.getBoolean("dsp_enabled_v3", false)
        val presetId = prefs.getString("dsp_preset", EqPreset.FLAT.id) ?: EqPreset.FLAT.id
        val bass = prefs.getInt("dsp_bass", 0).coerceIn(0, 800)
        val loud = prefs.getInt("dsp_loudness", 0).coerceIn(0, 600)
        val bands = defaultDisplayBands().map { band ->
            val savedMb = prefs.getInt("dsp_band_${band.index}", 0).coerceIn(band.minMb, band.maxMb)
            band.copy(levelMb = savedMb)
        }
        return DspState(
            enabled = enabled,
            presetId = presetId,
            bassStrength = bass,
            loudnessGainMb = loud,
            bands = bands
        )
    }

    fun attachToSession(audioSessionId: Int) {
        if (audioSessionId <= 0) return
        if (audioSessionId == currentSessionId && (_state.value.enabled == (equalizer != null))) return
        releaseEffectsOnly()
        currentSessionId = audioSessionId
        if (_state.value.enabled) {
            createAndApplyEffects(audioSessionId)
        } else {
            onRecommendedVolumeScaleChanged?.invoke(1.0f)
        }
    }

    private fun createAndApplyEffects(sessionId: Int) {
        runCatching {
            val eq = Equalizer(0, sessionId)
            equalizer = eq
            val numBands = eq.numberOfBands.toInt().coerceIn(1, 5)
            val range = eq.bandLevelRange
            val minMb = range[0].toInt().coerceAtLeast(-1200)
            val maxMb = range[1].toInt().coerceAtMost(1200)

            val updatedBands = (0 until numBands).map { idx ->
                val hz = (eq.getCenterFreq(idx.toShort()) / 1000).coerceAtLeast(20)
                val savedMb = prefs.getInt("dsp_band_$idx", 0).coerceIn(minMb, maxMb)
                EqBandState(idx, hz, savedMb, minMb, maxMb)
            }
            _state.value = _state.value.copy(bands = updatedBands)
        }

        runCatching { bassBoost = BassBoost(0, sessionId) }
        runCatching { loudness = LoudnessEnhancer(sessionId) }

        // Soft brickwall limiter at -0.5 dBFS on Android 9+ to prevent digital clipping
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching {
                val cfg = DynamicsProcessing.Config.Builder(
                    DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                    2,
                    false, 0,
                    false, 0,
                    false, 0,
                    true
                ).build()
                val dp = DynamicsProcessing(0, sessionId, cfg)
                val lim = DynamicsProcessing.Limiter(true, true, 0, 2f, 60f, 10f, -0.5f, 0f)
                dp.setLimiterAllChannelsTo(lim)
                dp.enabled = true
                limiter = dp
            }
        }

        applyAllToHardware()
    }

    fun setEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("dsp_enabled_v3", enabled).apply()
        _state.value = _state.value.copy(enabled = enabled)
        if (!enabled) {
            releaseEffectsOnly()
            onRecommendedVolumeScaleChanged?.invoke(1.0f)
        } else if (currentSessionId > 0) {
            createAndApplyEffects(currentSessionId)
        }
    }

    fun applyPreset(presetId: String) {
        val preset = EqPreset.entries.firstOrNull { it.id == presetId } ?: EqPreset.FLAT
        val current = _state.value
        val newBands = current.bands.mapIndexed { idx, band ->
            val pct = preset.bandPercents.getOrElse(idx) { 0 }
            val mb = if (pct >= 0) {
                ((band.maxMb * pct) / 100.0).roundToInt()
            } else {
                ((kotlin.math.abs(band.minMb) * pct) / 100.0).roundToInt()
            }
            band.copy(levelMb = mb.coerceIn(band.minMb, band.maxMb))
        }
        val editor = prefs.edit().putString("dsp_preset", preset.id)
        newBands.forEach { editor.putInt("dsp_band_${it.index}", it.levelMb) }
        editor.apply()

        _state.value = current.copy(presetId = preset.id, bands = newBands)
        if (current.enabled) applyAllToHardware()
    }

    fun setBandLevel(index: Int, levelMb: Int) {
        val current = _state.value
        val newBands = current.bands.map { band ->
            if (band.index == index) {
                band.copy(levelMb = levelMb.coerceIn(band.minMb, band.maxMb))
            } else {
                band
            }
        }
        val target = newBands.firstOrNull { it.index == index } ?: return
        prefs.edit()
            .putString("dsp_preset", EqPreset.CUSTOM.id)
            .putInt("dsp_band_$index", target.levelMb)
            .apply()

        _state.value = current.copy(presetId = EqPreset.CUSTOM.id, bands = newBands)
        if (current.enabled) applyAllToHardware()
    }

    fun setBassBoost(strength: Int) {
        val clamped = strength.coerceIn(0, 800)
        prefs.edit().putInt("dsp_bass", clamped).apply()
        _state.value = _state.value.copy(bassStrength = clamped)
        if (_state.value.enabled) applyAllToHardware()
    }

    fun setLoudnessGain(gainMb: Int) {
        val clamped = gainMb.coerceIn(0, 600)
        prefs.edit().putInt("dsp_loudness", clamped).apply()
        _state.value = _state.value.copy(loudnessGainMb = clamped)
        if (_state.value.enabled) applyAllToHardware()
    }

    fun computeHeadroomScale(s: DspState): Float {
        if (!s.enabled) return 1.0f
        val maxBandDb = (s.bands.maxOfOrNull { it.levelMb } ?: 0).coerceAtLeast(0) / 100.0
        val bassDb = (s.bassStrength / 1000.0) * 3.0
        val totalPeakBoostDb = (maxBandDb + bassDb).coerceIn(0.0, 9.0)
        return 10.0.pow(-totalPeakBoostDb / 20.0).toFloat().coerceIn(0.35f, 1.0f)
    }

    private fun applyAllToHardware() {
        val s = _state.value
        onRecommendedVolumeScaleChanged?.invoke(computeHeadroomScale(s))
        runCatching {
            equalizer?.let { eq ->
                eq.enabled = s.enabled
                s.bands.forEach { band ->
                    if (band.index < eq.numberOfBands) {
                        eq.setBandLevel(band.index.toShort(), band.levelMb.toShort())
                    }
                }
            }
        }
        runCatching {
            bassBoost?.let { bb ->
                bb.enabled = s.enabled && s.bassStrength > 0
                if (bb.strengthSupported) {
                    bb.setStrength(s.bassStrength.toShort())
                }
            }
        }
        runCatching {
            loudness?.let { le ->
                le.enabled = s.enabled && s.loudnessGainMb > 0
                le.setTargetGain(s.loudnessGainMb)
            }
        }
    }

    private fun releaseEffectsOnly() {
        runCatching { equalizer?.release() }
        runCatching { bassBoost?.release() }
        runCatching { loudness?.release() }
        runCatching { limiter?.release() }
        equalizer = null
        bassBoost = null
        loudness = null
        limiter = null
    }

    fun release() {
        releaseEffectsOnly()
        currentSessionId = 0
    }
}
