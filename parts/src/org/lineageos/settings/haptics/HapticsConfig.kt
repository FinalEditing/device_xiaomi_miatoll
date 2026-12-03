/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.haptics

import android.os.VibrationAttributes
import android.os.Vibrator

/**
 * Hardware haptic controller family detected on this device.
 */
enum class HapticsChip {
    AW8624,
    DRV2624,
    GENERIC_HAL_ONLY,
}

/**
 * Dynamically probed sysfs capabilities for the detected LRA hardware IC.
 */
data class HapticsCapabilities(
    val chip: HapticsChip = HapticsChip.GENERIC_HAL_ONLY,
    val basePath: String? = null,
    val hasUlevel: Boolean = false,
    val hasGain: Boolean = false,
    val hasVbatComp: Boolean = false,
    val hasBrake: Boolean = false,
    val hasContDrv: Boolean = false,
    val hasCali: Boolean = false,
    val hasOscCali: Boolean = false,
    val hasVbatMonitor: Boolean = false,
    val hasLraResistance: Boolean = false,
    val hasRecover: Boolean = false,
) {
    val hasHardwareTuning: Boolean
        get() = hasUlevel || hasGain || hasVbatComp || hasBrake || hasContDrv

    val hasCalibrationOrDiagnostics: Boolean
        get() = hasCali || hasOscCali || hasVbatMonitor || hasLraResistance || hasRecover
}

/**
 * Interactive tactile test effects available in the Live Test Lab.
 */
enum class HapticsTestEffect(val key: String) {
    CLICK("click"),
    DOUBLE_CLICK("double_click"),
    TICK("tick"),
    HEAVY_CLICK("heavy_click"),
    RING("ring"),
    NOTIFICATION("notification"),
    ALARM("alarm"),
}

/**
 * Complete snapshot of all system-wide, per-channel, call, event, and LRA hardware haptics settings.
 */
data class HapticsConfig(
    // Master vibration switch (Settings.System.VIBRATE_ON)
    val masterEnabled: Boolean = true,

    // Continuous 0..150% per-channel intensities (0 = OFF, 1..150 = active with ScaleParam)
    val ringPercent: Int = 75,
    val notificationPercent: Int = 75,
    val alarmPercent: Int = 75,
    val touchPercent: Int = 75,
    val mediaPercent: Int = 75,

    // Independent 4-step framework intensity channels (0 = OFF, 1 = LOW, 2 = MEDIUM, 3 = HIGH)
    val keyboardLevel: Int = Vibrator.VIBRATION_INTENSITY_MEDIUM,
    val hardwareFeedbackLevel: Int = Vibrator.VIBRATION_INTENSITY_MEDIUM,
    val gestureInputLevel: Int = Vibrator.VIBRATION_INTENSITY_MEDIUM,

    // Ringtone patterns & in-call haptics
    val ringtonePattern: Int = 0, // 0..5 (5 = custom)
    val customPatternPulse1Ms: Int = 0,
    val customPatternPulse2Ms: Int = 800,
    val customPatternPulse3Ms: Int = 800,
    val rampingRinger: Boolean = false,
    val vibrateOnConnect: Boolean = true,
    val vibrateOnCallWaiting: Boolean = true,
    val vibrateOnDisconnect: Boolean = true,

    // Granular system event toggles
    val fpSuccessVibrate: Boolean = true,
    val fpErrorVibrate: Boolean = true,
    val backGestureHaptic: Boolean = true,
    val volumeSliderHaptic: Boolean = true,
    val chargingVibrate: Boolean = true,
    val dozeTapVibrate: Boolean = true,
    val dozeDoubleTapVibrate: Boolean = true,
    val dozePickupVibrate: Boolean = true,
    val vibrateInputDevices: Boolean = false,
    val showVibrateIcon: Boolean = false,

    // Direct LRA hardware motor tuning (AW8624 / DRV2624)
    val motorMasterPercent: Int = 100, // maps to ulevel 0..128 (default 128)
    val waveformDrivePercent: Int = 100, // maps to gain 32..255 (default 128 = 0x80)
    val activeBrakeCycles: Int = 3, // AW8624 cont_num_brk 0..7 (default 3)
    val vbatCompensation: Boolean = false, // AW8624 ram_vbat_comp 0/1
    val contDriveLevel: Int = 100, // AW8624 cont_drv lvl 40..127 (default 100)
    val contDriveOverdrive: Int = 105, // AW8624 cont_drv lvl_ov 40..127 (default 105)
    val applyHardwareOnBoot: Boolean = true,
) {
    /** Maps a continuous percentage (0..150) to Android's 0..3 discrete Vibrator intensity tier. */
    companion object {
        const val PCT_OFF = 0
        const val PCT_MIN_ACTIVE = 5
        const val PCT_MAX = 150
        const val MOTOR_MIN_PCT = 10
        const val MOTOR_MAX_PCT = 100
        const val DRIVE_MIN_PCT = 25
        const val DRIVE_MAX_PCT = 200
        const val BRAKE_MIN = 0
        const val BRAKE_MAX = 7
        const val CONT_DRV_MIN = 40
        const val CONT_DRV_MAX = 127
        const val CUSTOM_PATTERN_ID = 5
        const val CUSTOM_PULSE_MIN_MS = 0
        const val CUSTOM_PULSE_MAX_MS = 1000

        // Matches SM6250Frameworks config_vibrationIntensityScaleFactors [0.45, 0.75, 1.0]
        const val BASE_SCALE_LOW = 0.45f
        const val BASE_SCALE_MEDIUM = 0.75f
        const val BASE_SCALE_HIGH = 1.00f

        fun percentToTier(percent: Int): Int = when {
            percent <= 0 -> Vibrator.VIBRATION_INTENSITY_OFF
            percent < 40 -> Vibrator.VIBRATION_INTENSITY_LOW
            percent < 80 -> Vibrator.VIBRATION_INTENSITY_MEDIUM
            else -> Vibrator.VIBRATION_INTENSITY_HIGH
        }

        fun tierToDefaultPercent(tier: Int): Int = when (tier) {
            Vibrator.VIBRATION_INTENSITY_OFF -> 0
            Vibrator.VIBRATION_INTENSITY_LOW -> 35
            Vibrator.VIBRATION_INTENSITY_MEDIUM -> 75
            Vibrator.VIBRATION_INTENSITY_HIGH -> 100
            else -> 75
        }

        fun baseScaleForTier(tier: Int): Float = when (tier) {
            Vibrator.VIBRATION_INTENSITY_LOW -> BASE_SCALE_LOW
            Vibrator.VIBRATION_INTENSITY_MEDIUM -> BASE_SCALE_MEDIUM
            Vibrator.VIBRATION_INTENSITY_HIGH -> BASE_SCALE_HIGH
            else -> 1.0f
        }

        /**
         * Computes the adaptive scale passed to IVibratorControlService so that
         * effectiveScale = baseScale(tier) * adaptiveScale == percent / 100f.
         */
        fun computeAdaptiveScale(percent: Int): Float {
            if (percent <= 0) return 1.0f
            val clamped = percent.coerceIn(1, PCT_MAX)
            val tier = percentToTier(clamped)
            val base = baseScaleForTier(tier)
            return ((clamped / 100f) / base).coerceIn(0.05f, 2.0f)
        }

        fun percentToUlevel(percent: Int): Int =
            ((percent.coerceIn(0, 100) * HapticsNode.ULEVEL_MAX + 50) / 100)
                .coerceIn(0, HapticsNode.ULEVEL_MAX)

        fun ulevelToPercent(ulevel: Int): Int =
            ((ulevel.coerceIn(0, HapticsNode.ULEVEL_MAX) * 100 + HapticsNode.ULEVEL_MAX / 2) /
                HapticsNode.ULEVEL_MAX).coerceIn(0, 100)

        fun percentToGain(percent: Int): Int =
            ((percent.coerceIn(DRIVE_MIN_PCT, DRIVE_MAX_PCT) * HapticsNode.GAIN_NOMINAL + 50) / 100)
                .coerceIn(HapticsNode.GAIN_MIN, HapticsNode.GAIN_MAX)

        fun gainToPercent(gain: Int): Int =
            ((gain.coerceIn(HapticsNode.GAIN_MIN, HapticsNode.GAIN_MAX) * 100 +
                HapticsNode.GAIN_NOMINAL / 2) / HapticsNode.GAIN_NOMINAL)
                .coerceIn(DRIVE_MIN_PCT, DRIVE_MAX_PCT)

        fun usageForChannelKey(key: String): Int = when (key) {
            "haptics_ring" -> VibrationAttributes.USAGE_RINGTONE
            "haptics_notification" -> VibrationAttributes.USAGE_NOTIFICATION
            "haptics_alarm" -> VibrationAttributes.USAGE_ALARM
            "haptics_touch" -> VibrationAttributes.USAGE_TOUCH
            "haptics_media" -> VibrationAttributes.USAGE_MEDIA
            "haptics_keyboard" -> VibrationAttributes.USAGE_IME_FEEDBACK
            "haptics_hardware" -> VibrationAttributes.USAGE_HARDWARE_FEEDBACK
            "haptics_gesture" -> VibrationAttributes.USAGE_GESTURE_INPUT
            else -> VibrationAttributes.USAGE_TOUCH
        }
    }
}

/**
 * Curated system-wide vibration & motor profiles.
 */
enum class HapticsProfile(
    val key: String,
    val ringPercent: Int,
    val notificationPercent: Int,
    val alarmPercent: Int,
    val touchPercent: Int,
    val mediaPercent: Int,
    val keyboardLevel: Int,
    val hardwareFeedbackLevel: Int,
    val gestureInputLevel: Int,
    val motorMasterPercent: Int,
    val waveformDrivePercent: Int,
    val activeBrakeCycles: Int,
    val vbatCompensation: Boolean,
    val disableExtraEvents: Boolean = false,
) {
    BALANCED(
        key = "balanced",
        ringPercent = 75,
        notificationPercent = 75,
        alarmPercent = 75,
        touchPercent = 75,
        mediaPercent = 75,
        keyboardLevel = Vibrator.VIBRATION_INTENSITY_MEDIUM,
        hardwareFeedbackLevel = Vibrator.VIBRATION_INTENSITY_MEDIUM,
        gestureInputLevel = Vibrator.VIBRATION_INTENSITY_MEDIUM,
        motorMasterPercent = 100,
        waveformDrivePercent = 100,
        activeBrakeCycles = 3,
        vbatCompensation = false,
    ),
    FLAGSHIP_CRISP(
        key = "flagship_crisp",
        ringPercent = 100,
        notificationPercent = 90,
        alarmPercent = 100,
        touchPercent = 85,
        mediaPercent = 85,
        keyboardLevel = Vibrator.VIBRATION_INTENSITY_HIGH,
        hardwareFeedbackLevel = Vibrator.VIBRATION_INTENSITY_HIGH,
        gestureInputLevel = Vibrator.VIBRATION_INTENSITY_MEDIUM,
        motorMasterPercent = 100,
        waveformDrivePercent = 120,
        activeBrakeCycles = 6,
        vbatCompensation = true,
    ),
    STRONG_POCKET(
        key = "strong_pocket",
        ringPercent = 150,
        notificationPercent = 135,
        alarmPercent = 150,
        touchPercent = 100,
        mediaPercent = 115,
        keyboardLevel = Vibrator.VIBRATION_INTENSITY_HIGH,
        hardwareFeedbackLevel = Vibrator.VIBRATION_INTENSITY_HIGH,
        gestureInputLevel = Vibrator.VIBRATION_INTENSITY_HIGH,
        motorMasterPercent = 100,
        waveformDrivePercent = 175,
        activeBrakeCycles = 4,
        vbatCompensation = true,
    ),
    GENTLE_DESK(
        key = "gentle_desk",
        ringPercent = 45,
        notificationPercent = 40,
        alarmPercent = 65,
        touchPercent = 35,
        mediaPercent = 40,
        keyboardLevel = Vibrator.VIBRATION_INTENSITY_LOW,
        hardwareFeedbackLevel = Vibrator.VIBRATION_INTENSITY_LOW,
        gestureInputLevel = Vibrator.VIBRATION_INTENSITY_LOW,
        motorMasterPercent = 65,
        waveformDrivePercent = 80,
        activeBrakeCycles = 5,
        vbatCompensation = true,
    ),
    BATTERY_MINIMAL(
        key = "battery_minimal",
        ringPercent = 90,
        notificationPercent = 50,
        alarmPercent = 100,
        touchPercent = 0,
        mediaPercent = 0,
        keyboardLevel = Vibrator.VIBRATION_INTENSITY_OFF,
        hardwareFeedbackLevel = Vibrator.VIBRATION_INTENSITY_LOW,
        gestureInputLevel = Vibrator.VIBRATION_INTENSITY_OFF,
        motorMasterPercent = 85,
        waveformDrivePercent = 100,
        activeBrakeCycles = 3,
        vbatCompensation = false,
        disableExtraEvents = true,
    );

    fun applyTo(base: HapticsConfig): HapticsConfig {
        val updated = base.copy(
            masterEnabled = true,
            ringPercent = ringPercent,
            notificationPercent = notificationPercent,
            alarmPercent = alarmPercent,
            touchPercent = touchPercent,
            mediaPercent = mediaPercent,
            keyboardLevel = keyboardLevel,
            hardwareFeedbackLevel = hardwareFeedbackLevel,
            gestureInputLevel = gestureInputLevel,
            motorMasterPercent = motorMasterPercent,
            waveformDrivePercent = waveformDrivePercent,
            activeBrakeCycles = activeBrakeCycles,
            vbatCompensation = vbatCompensation,
        )
        return if (disableExtraEvents) {
            updated.copy(
                backGestureHaptic = false,
                volumeSliderHaptic = false,
                chargingVibrate = false,
                dozeTapVibrate = false,
                dozeDoubleTapVibrate = false,
                dozePickupVibrate = false,
            )
        } else {
            updated
        }
    }

    fun matches(config: HapticsConfig, caps: HapticsCapabilities): Boolean {
        if (!config.masterEnabled) return false
        if (config.ringPercent != ringPercent) return false
        if (config.notificationPercent != notificationPercent) return false
        if (config.alarmPercent != alarmPercent) return false
        if (config.touchPercent != touchPercent) return false
        if (config.mediaPercent != mediaPercent) return false
        if (config.keyboardLevel != keyboardLevel) return false
        if (config.hardwareFeedbackLevel != hardwareFeedbackLevel) return false
        if (config.gestureInputLevel != gestureInputLevel) return false
        if (caps.hasUlevel && config.motorMasterPercent != motorMasterPercent) return false
        if (caps.hasGain && config.waveformDrivePercent != waveformDrivePercent) return false
        if (caps.hasBrake && config.activeBrakeCycles != activeBrakeCycles) return false
        if (caps.hasVbatComp && config.vbatCompensation != vbatCompensation) return false
        return true
    }

    companion object {
        const val KEY_CUSTOM = "custom"

        fun fromKey(key: String?): HapticsProfile? =
            entries.firstOrNull { it.key == key }

        fun detectKey(config: HapticsConfig, caps: HapticsCapabilities): String =
            entries.firstOrNull { it.matches(config, caps) }?.key ?: KEY_CUSTOM
    }
}

/**
 * Snapshot of live hardware and framework telemetry displayed in Diagnostics & Hero card.
 */
data class HapticsTelemetry(
    val capabilities: HapticsCapabilities,
    val controlBridgeActive: Boolean,
    val hasAmplitudeControl: Boolean,
    val hasPredefinedEffects: Boolean,
    val cachedF0Hz: Float?, // safe non-actuating cached F0
    val calibratedF0Hz: Float?, // populated after user-triggered calibration
    val vbatMv: Int?,
    val coilResistanceMohm: Int?, // populated only on explicit diagnostic check
    val recoveryCount: Int?,
    val ulevelRaw: Int?,
    val gainRaw: Int?,
)
