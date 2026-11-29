/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.clearspeaker

import android.content.Context
import android.media.AudioDeviceInfo

enum class SpeakerTarget(val key: String) {
    BOTH("both"),
    BOTTOM("bottom"),
    EARPIECE("earpiece");

    companion object {
        fun fromKey(key: String?): SpeakerTarget =
            entries.firstOrNull { it.key == key } ?: BOTH
    }
}

enum class CleanMode(val key: String) {
    AUTO_PRO("auto_pro"),
    DEEP_PULSE("deep_pulse"),
    FULL_SWEEP("full_sweep");

    companion object {
        fun fromKey(key: String?): CleanMode =
            entries.firstOrNull { it.key == key } ?: AUTO_PRO
    }
}

enum class StopReason {
    COMPLETED,
    USER_CANCELLED,
    FOCUS_LOST,
    WIRED_CONNECTED,
    NO_SPEAKER,
    ERROR,
}

data class DeviceOutputs(
    val bottomSpeaker: AudioDeviceInfo? = null,
    val earpiece: AudioDeviceInfo? = null,
    val wiredHeadsetConnected: Boolean = false,
    val bluetoothConnected: Boolean = false,
) {
    val hasBottomSpeaker: Boolean get() = bottomSpeaker != null
    val hasEarpiece: Boolean get() = earpiece != null
    val hasAnyBuiltinSpeaker: Boolean get() = hasBottomSpeaker || hasEarpiece
}

data class CleanStatus(
    val isRunning: Boolean = false,
    val activeTarget: SpeakerTarget? = null,
    val activePhaseIndex: Int = 0,
    val totalPhases: Int = 1,
    val elapsedMs: Long = 0L,
    val totalMs: Long = TOTAL_DURATION_MS,
    val currentHz: Float = 0f,
    val envelopeLevel: Float = 0f,
    val isSweepStage: Boolean = false,
    val outputs: DeviceOutputs = DeviceOutputs(),
    val stopReason: StopReason? = null,
) {
    val remainingMs: Long
        get() = (totalMs - elapsedMs).coerceAtLeast(0L)

    val progressFraction: Float
        get() = if (totalMs > 0L) (elapsedMs.toFloat() / totalMs.toFloat()).coerceIn(0f, 1f) else 0f

    companion object {
        const val TOTAL_DURATION_MS = 10_000L
        const val PHASE_SPLIT_MS = 5_000L
    }
}

class ClearSpeakerPrefs(context: Context) {

    private val prefs = context.createDeviceProtectedStorageContext()
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var speakerTarget: SpeakerTarget
        get() = SpeakerTarget.fromKey(prefs.getString(KEY_TARGET, SpeakerTarget.BOTH.key))
        set(value) {
            prefs.edit().putString(KEY_TARGET, value.key).apply()
        }

    var cleanMode: CleanMode
        get() = CleanMode.fromKey(prefs.getString(KEY_MODE, CleanMode.AUTO_PRO.key))
        set(value) {
            prefs.edit().putString(KEY_MODE, value.key).apply()
        }

    var maxVolumeBoost: Boolean
        get() = prefs.getBoolean(KEY_MAX_VOLUME, true)
        set(value) {
            prefs.edit().putBoolean(KEY_MAX_VOLUME, value).apply()
        }

    var vibrationAssist: Boolean
        get() = prefs.getBoolean(KEY_VIBRATION_ASSIST, true)
        set(value) {
            prefs.edit().putBoolean(KEY_VIBRATION_ASSIST, value).apply()
        }

    companion object {
        private const val PREFS_NAME = "clear_speaker_prefs"
        const val KEY_TARGET = "clear_speaker_target"
        const val KEY_MODE = "clear_speaker_mode"
        const val KEY_MAX_VOLUME = "clear_speaker_max_volume"
        const val KEY_VIBRATION_ASSIST = "clear_speaker_vibration_assist"
    }
}
