package com.auve.core.player

import android.media.audiofx.Equalizer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class EqualizerState(
    val isSupported: Boolean = false,
    val isEnabled: Boolean = false,
    val presetNames: List<String> = emptyList(),
    val selectedPresetIndex: Int = 0,
    val minBandLevelMb: Int = -1500,
    val maxBandLevelMb: Int = 1500,
    val bands: List<EqualizerBandInfo> = emptyList(),
)

/**
 * Safely manages the device hardware Equalizer attached to ExoPlayer's active audioSessionId.
 * Honestly reports `isSupported = false` when the device does not expose an AudioEffect.
 */
object AuveEqualizerCoordinator : EqualizerController {
    private val _legacyState = MutableStateFlow(EqualizerState())
    private val _state = MutableStateFlow(EqualizerControlState())
    override val state: StateFlow<EqualizerControlState> = _state.asStateFlow()
    val legacyState: StateFlow<EqualizerState> = _legacyState.asStateFlow()

    private var equalizer: Equalizer? = null
    private var attachedSessionId: Int = 0
    private var desiredEnabled: Boolean = false
    private var desiredPreset: Int = 0
    private val customBandLevels = mutableMapOf<Int, Int>()

    @Synchronized
    fun attachToSession(audioSessionId: Int) {
        if (audioSessionId <= 0 || audioSessionId == attachedSessionId) return
        release()
        attachedSessionId = audioSessionId
        val created = runCatching { Equalizer(0, audioSessionId) }.getOrNull()
        if (created == null) {
            _legacyState.value = EqualizerState(isSupported = false)
            _state.value = EqualizerControlState(isSupported = false)
            return
        }
        equalizer = created
        val presets = buildList {
            val count = created.numberOfPresets.toInt().coerceAtLeast(0)
            for (i in 0 until count) {
                add(created.getPresetName(i.toShort()))
            }
        }
        applySettingsLocked(desiredEnabled, desiredPreset, presets)
    }

    @Synchronized
    override fun applySettings(enabled: Boolean, presetIndex: Int) {
        desiredEnabled = enabled
        desiredPreset = presetIndex.coerceAtLeast(0)
        customBandLevels.clear()
        val presets = _state.value.presetNames
        if (equalizer != null) {
            applySettingsLocked(desiredEnabled, desiredPreset, presets)
        } else {
            _state.value = _state.value.copy(
                isEnabled = desiredEnabled,
                selectedPresetIndex = desiredPreset,
            )
        }
    }

    @Synchronized
    override fun setBandLevel(bandIndex: Int, levelMb: Int) {
        val eq = equalizer ?: return
        val range = runCatching { eq.bandLevelRange }.getOrNull()
        val minMb = range?.getOrNull(0)?.toInt() ?: -1500
        val maxMb = range?.getOrNull(1)?.toInt() ?: 1500
        val clamped = levelMb.coerceIn(minMb, maxMb)
        customBandLevels[bandIndex] = clamped
        runCatching {
            eq.enabled = true
            desiredEnabled = true
            eq.setBandLevel(bandIndex.toShort(), clamped.toShort())
        }
        publishStateLocked(eq, desiredPreset, _state.value.presetNames)
    }

    private fun applySettingsLocked(
        enabled: Boolean,
        presetIndex: Int,
        presets: List<String>,
    ) {
        val eq = equalizer ?: return
        val safePreset = if (presets.isNotEmpty()) presetIndex.coerceIn(0, presets.lastIndex) else 0
        runCatching {
            if (presets.isNotEmpty()) {
                eq.usePreset(safePreset.toShort())
            }
            customBandLevels.forEach { (bandIdx, lvl) ->
                eq.setBandLevel(bandIdx.toShort(), lvl.toShort())
            }
            eq.enabled = enabled
        }
        publishStateLocked(eq, safePreset, presets)
    }

    private fun publishStateLocked(
        eq: Equalizer,
        safePreset: Int,
        presets: List<String>,
    ) {
        val range = runCatching { eq.bandLevelRange }.getOrNull()
        val minMb = range?.getOrNull(0)?.toInt() ?: -1500
        val maxMb = range?.getOrNull(1)?.toInt() ?: 1500
        val bands = buildList {
            val count = runCatching { eq.numberOfBands.toInt() }.getOrDefault(0)
            for (i in 0 until count) {
                val freqHz = runCatching { (eq.getCenterFreq(i.toShort()) / 1000).coerceAtLeast(1) }.getOrDefault(60)
                val levelMb = runCatching { eq.getBandLevel(i.toShort()).toInt() }.getOrDefault(0)
                add(EqualizerBandInfo(bandIndex = i, centerFreqHz = freqHz, levelMb = levelMb))
            }
        }
        _legacyState.value = EqualizerState(
            isSupported = true,
            isEnabled = desiredEnabled,
            presetNames = presets,
            selectedPresetIndex = safePreset,
            minBandLevelMb = minMb,
            maxBandLevelMb = maxMb,
            bands = bands,
        )
        _state.value = EqualizerControlState(
            isSupported = true,
            isEnabled = desiredEnabled,
            presetNames = presets,
            selectedPresetIndex = safePreset,
            minBandLevelMb = minMb,
            maxBandLevelMb = maxMb,
            bands = bands,
        )
    }

    @Synchronized
    fun release() {
        runCatching { equalizer?.release() }
        equalizer = null
        attachedSessionId = 0
    }
}
