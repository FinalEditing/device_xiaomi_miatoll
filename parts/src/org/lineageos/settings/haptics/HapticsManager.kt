/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.haptics

import android.content.Context
import android.content.SharedPreferences
import android.database.ContentObserver
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.Log
import java.util.concurrent.Executors

/**
 * Central state manager for the Vibration & Haptics Control Studio.
 *
 * Coordinates all three control layers:
 * 1. Android System/Secure Settings & AudioManager (all 8 channels, ringtone patterns, events)
 * 2. IVibratorControlService continuous per-channel scaling via [HapticsControlBridge]
 * 3. Direct AW8624 / DRV2624 LRA hardware sysfs nodes via [HapticsNode]
 */
class HapticsManager private constructor(context: Context) {

    private val appContext: Context = context.applicationContext
    private val deviceProtectedContext: Context =
        appContext.createDeviceProtectedStorageContext()
    private val prefs: SharedPreferences =
        deviceProtectedContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val audioManager: AudioManager =
        appContext.getSystemService(AudioManager::class.java)
    private val vibrator: Vibrator =
        appContext.getSystemService(VibratorManager::class.java).defaultVibrator

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    private var suppressObserver = false

    @Volatile
    private var lastCalibratedF0Hz: Float? = null

    @Volatile
    private var lastCoilResistanceMohm: Int? = null

    @Volatile
    private var lastPreviewUptimeMs: Long = 0L

    val capabilities: HapticsCapabilities
        get() = HapticsNode.probe()

    private val externalSettingsObserver = object : ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            if (suppressObserver) return
            reconcileFromExternalSystemChange(uri)
        }
    }

    @Volatile
    private var observerRegistered = false

    /**
     * Called once at persistent Application startup to bind IVibratorControlService and
     * begin observing external native Settings changes.
     */
    fun initializePersistentBridge() {
        registerExternalObserver()
        val config = loadConfig()
        HapticsControlBridge.applyChannelScales(config)
    }

    /**
     * Restores persisted hardware motor parameters and continuous channel scales on boot.
     */
    fun restoreOnBoot() {
        registerExternalObserver()
        val config = loadConfig()
        HapticsControlBridge.applyChannelScales(config)
        if (config.applyHardwareOnBoot) {
            val caps = HapticsNode.probe(force = true)
            applyHardwareNodes(config, caps)
            Log.i(TAG, "Restored haptics hardware & channel scales on boot: chip=${caps.chip}")
        }
    }

    private fun registerExternalObserver() {
        if (observerRegistered) return
        val cr = appContext.contentResolver
        val uris = listOf(
            Settings.System.getUriFor(Settings.System.VIBRATE_ON),
            Settings.System.getUriFor(Settings.System.RING_VIBRATION_INTENSITY),
            Settings.System.getUriFor(Settings.System.NOTIFICATION_VIBRATION_INTENSITY),
            Settings.System.getUriFor(Settings.System.ALARM_VIBRATION_INTENSITY),
            Settings.System.getUriFor(Settings.System.HAPTIC_FEEDBACK_INTENSITY),
            Settings.System.getUriFor(Settings.System.HAPTIC_FEEDBACK_ENABLED),
            Settings.System.getUriFor(Settings.System.MEDIA_VIBRATION_INTENSITY),
        )
        for (uri in uris) {
            try {
                cr.registerContentObserver(uri, false, externalSettingsObserver)
            } catch (e: Exception) {
                Log.w(TAG, "Failed registering observer for $uri: ${e.message}")
            }
        }
        observerRegistered = true
    }

    /**
     * When the user changes a coarse slider in native Android Settings, keep our stored
     * percentage in sync so our adaptive scale never fights native Settings.
     */
    private fun reconcileFromExternalSystemChange(uri: Uri?) {
        val cr = appContext.contentResolver
        val editor = prefs.edit()
        var changed = false

        fun syncChannel(settingKey: String, prefKey: String) {
            if (uri != null && !uri.toString().endsWith(settingKey)) return
            val tier = Settings.System.getInt(cr, settingKey, Vibrator.VIBRATION_INTENSITY_MEDIUM)
            val savedPct = prefs.getInt(prefKey, HapticsConfig.tierToDefaultPercent(tier))
            if (HapticsConfig.percentToTier(savedPct) != tier) {
                editor.putInt(prefKey, HapticsConfig.tierToDefaultPercent(tier))
                changed = true
            }
        }

        syncChannel(Settings.System.RING_VIBRATION_INTENSITY, KEY_RING_PCT)
        syncChannel(Settings.System.NOTIFICATION_VIBRATION_INTENSITY, KEY_NOTIF_PCT)
        syncChannel(Settings.System.ALARM_VIBRATION_INTENSITY, KEY_ALARM_PCT)
        syncChannel(Settings.System.MEDIA_VIBRATION_INTENSITY, KEY_MEDIA_PCT)

        if (uri == null ||
            uri.toString().endsWith(Settings.System.HAPTIC_FEEDBACK_INTENSITY) ||
            uri.toString().endsWith(Settings.System.HAPTIC_FEEDBACK_ENABLED)
        ) {
            val enabled = Settings.System.getInt(cr, Settings.System.HAPTIC_FEEDBACK_ENABLED, 1) != 0
            val tier = if (!enabled) {
                Vibrator.VIBRATION_INTENSITY_OFF
            } else {
                Settings.System.getInt(
                    cr,
                    Settings.System.HAPTIC_FEEDBACK_INTENSITY,
                    Vibrator.VIBRATION_INTENSITY_MEDIUM,
                )
            }
            val savedPct = prefs.getInt(KEY_TOUCH_PCT, HapticsConfig.tierToDefaultPercent(tier))
            if (HapticsConfig.percentToTier(savedPct) != tier) {
                editor.putInt(KEY_TOUCH_PCT, HapticsConfig.tierToDefaultPercent(tier))
                changed = true
            }
        }

        if (changed) {
            editor.apply()
            HapticsControlBridge.applyChannelScales(loadConfig())
        }
        HapticsSummaryProvider.notifyChanged(appContext)
    }

    /**
     * Loads live state by merging Settings.System/Secure, SharedPreferences fine percentages,
     * and live kernel sysfs values.
     */
    fun loadConfig(): HapticsConfig {
        val cr = appContext.contentResolver
        val caps = HapticsNode.probe()

        val masterEnabled = Settings.System.getInt(cr, Settings.System.VIBRATE_ON, 1) != 0

        val ringTier = Settings.System.getInt(
            cr,
            Settings.System.RING_VIBRATION_INTENSITY,
            Vibrator.VIBRATION_INTENSITY_MEDIUM,
        )
        val notifTier = Settings.System.getInt(
            cr,
            Settings.System.NOTIFICATION_VIBRATION_INTENSITY,
            Vibrator.VIBRATION_INTENSITY_MEDIUM,
        )
        val alarmTier = Settings.System.getInt(
            cr,
            Settings.System.ALARM_VIBRATION_INTENSITY,
            Vibrator.VIBRATION_INTENSITY_MEDIUM,
        )
        val hapticEnabled = Settings.System.getInt(cr, Settings.System.HAPTIC_FEEDBACK_ENABLED, 1) != 0
        val touchTier = if (!hapticEnabled) {
            Vibrator.VIBRATION_INTENSITY_OFF
        } else {
            Settings.System.getInt(
                cr,
                Settings.System.HAPTIC_FEEDBACK_INTENSITY,
                Vibrator.VIBRATION_INTENSITY_MEDIUM,
            )
        }
        val mediaTier = Settings.System.getInt(
            cr,
            Settings.System.MEDIA_VIBRATION_INTENSITY,
            Vibrator.VIBRATION_INTENSITY_MEDIUM,
        )

        val ringPct = resolveChannelPercent(KEY_RING_PCT, ringTier)
        val notifPct = resolveChannelPercent(KEY_NOTIF_PCT, notifTier)
        val alarmPct = resolveChannelPercent(KEY_ALARM_PCT, alarmTier)
        val touchPct = resolveChannelPercent(KEY_TOUCH_PCT, touchTier)
        val mediaPct = resolveChannelPercent(KEY_MEDIA_PCT, mediaTier)

        val keyboardEnabled = Settings.System.getInt(
            cr,
            Settings.System.KEYBOARD_VIBRATION_ENABLED,
            1,
        ) != 0
        val keyboardLevel = if (!keyboardEnabled) {
            Vibrator.VIBRATION_INTENSITY_OFF
        } else {
            Settings.System.getInt(
                cr,
                Settings.System.KEYBOARD_VIBRATION_INTENSITY,
                Vibrator.VIBRATION_INTENSITY_MEDIUM,
            ).coerceIn(Vibrator.VIBRATION_INTENSITY_OFF, Vibrator.VIBRATION_INTENSITY_HIGH)
        }

        val hardwareLevel = Settings.System.getInt(
            cr,
            Settings.System.HARDWARE_HAPTIC_FEEDBACK_INTENSITY,
            if (touchTier == Vibrator.VIBRATION_INTENSITY_OFF) {
                Vibrator.VIBRATION_INTENSITY_MEDIUM
            } else {
                touchTier
            },
        ).coerceIn(Vibrator.VIBRATION_INTENSITY_OFF, Vibrator.VIBRATION_INTENSITY_HIGH)

        val gestureLevel = Settings.System.getInt(
            cr,
            Settings.System.GESTURE_INPUT_VIBRATION_INTENSITY,
            Vibrator.VIBRATION_INTENSITY_MEDIUM,
        ).coerceIn(Vibrator.VIBRATION_INTENSITY_OFF, Vibrator.VIBRATION_INTENSITY_HIGH)

        val ringtonePattern = Settings.System.getInt(
            cr,
            Settings.System.RINGTONE_VIBRATION_PATTERN,
            0,
        ).coerceIn(0, HapticsConfig.CUSTOM_PATTERN_ID)

        val customPulses = parseCustomPattern(
            Settings.System.getString(cr, Settings.System.CUSTOM_RINGTONE_VIBRATION_PATTERN),
        )

        val liveUlevel = HapticsNode.readUlevel(caps)
        val motorPct = liveUlevel?.let { HapticsConfig.ulevelToPercent(it) }
            ?: prefs.getInt(KEY_MOTOR_MASTER_PCT, 100)

        val liveGain = HapticsNode.readGain(caps)
        val drivePct = liveGain?.let { HapticsConfig.gainToPercent(it) }
            ?: prefs.getInt(KEY_WAVEFORM_DRIVE_PCT, 100)

        val brakeCycles = HapticsNode.readBrakeCycles(caps)
            ?: prefs.getInt(KEY_ACTIVE_BRAKE, HapticsNode.BRAKE_DEFAULT)

        val vbatComp = HapticsNode.readVbatComp(caps)
            ?: prefs.getBoolean(KEY_VBAT_COMP, false)

        val contDrv = HapticsNode.readContDrv(caps)
        val contDrvLvl = contDrv?.first ?: prefs.getInt(KEY_CONT_DRV_LVL, HapticsNode.CONT_DRV_DEFAULT)
        val contDrvOv = contDrv?.second ?: prefs.getInt(KEY_CONT_DRV_OV, HapticsNode.CONT_DRV_OV_DEFAULT)

        return HapticsConfig(
            masterEnabled = masterEnabled,
            ringPercent = ringPct,
            notificationPercent = notifPct,
            alarmPercent = alarmPct,
            touchPercent = touchPct,
            mediaPercent = mediaPct,
            keyboardLevel = keyboardLevel,
            hardwareFeedbackLevel = hardwareLevel,
            gestureInputLevel = gestureLevel,
            ringtonePattern = ringtonePattern,
            customPatternPulse1Ms = customPulses[0],
            customPatternPulse2Ms = customPulses[1],
            customPatternPulse3Ms = customPulses[2],
            rampingRinger = audioManager.isRampingRingerEnabled(),
            vibrateOnConnect = Settings.System.getInt(cr, Settings.System.VIBRATE_ON_CONNECT, 1) != 0,
            vibrateOnCallWaiting = Settings.System.getInt(cr, Settings.System.VIBRATE_ON_CALLWAITING, 1) != 0,
            vibrateOnDisconnect = Settings.System.getInt(cr, Settings.System.VIBRATE_ON_DISCONNECT, 1) != 0,
            fpSuccessVibrate = Settings.System.getInt(cr, Settings.System.FP_SUCCESS_VIBRATE, 1) != 0,
            fpErrorVibrate = Settings.System.getInt(cr, Settings.System.FP_ERROR_VIBRATE, 1) != 0,
            backGestureHaptic = Settings.Secure.getInt(cr, Settings.Secure.BACK_GESTURE_HAPTIC, 1) != 0,
            volumeSliderHaptic = Settings.Secure.getInt(cr, Settings.Secure.VOLUME_DIALOG_HAPTIC_FEEDBACK, 1) != 0,
            chargingVibrate = Settings.Secure.getInt(cr, Settings.Secure.CHARGING_VIBRATION_ENABLED, 1) != 0,
            dozeTapVibrate = Settings.Secure.getInt(cr, Settings.Secure.DOZE_TAP_GESTURE_VIBRATE, 1) != 0,
            dozeDoubleTapVibrate = Settings.Secure.getInt(cr, Settings.Secure.DOZE_DOUBLE_TAP_GESTURE_VIBRATE, 1) != 0,
            dozePickupVibrate = Settings.Secure.getInt(cr, Settings.Secure.DOZE_PICK_UP_GESTURE_VIBRATE, 1) != 0,
            vibrateInputDevices = Settings.System.getInt(cr, Settings.System.VIBRATE_INPUT_DEVICES, 0) != 0,
            showVibrateIcon = Settings.Secure.getInt(cr, Settings.Secure.STATUS_BAR_SHOW_VIBRATE_ICON, 0) != 0,
            motorMasterPercent = motorPct,
            waveformDrivePercent = drivePct,
            activeBrakeCycles = brakeCycles,
            vbatCompensation = vbatComp,
            contDriveLevel = contDrvLvl,
            contDriveOverdrive = contDrvOv,
            applyHardwareOnBoot = prefs.getBoolean(KEY_APPLY_ON_BOOT, true),
        )
    }

    private fun resolveChannelPercent(prefKey: String, systemTier: Int): Int {
        if (systemTier == Vibrator.VIBRATION_INTENSITY_OFF) return 0
        val stored = prefs.getInt(prefKey, -1)
        if (stored in 1..HapticsConfig.PCT_MAX && HapticsConfig.percentToTier(stored) == systemTier) {
            return stored
        }
        return HapticsConfig.tierToDefaultPercent(systemTier)
    }

    /**
     * Persists and applies the entire configuration atomically across System/Secure Settings,
     * IVibratorControlService, and AW8624/DRV2624 hardware sysfs nodes.
     */
    fun applyAndSave(config: HapticsConfig): HapticsConfig {
        val sanitized = sanitize(config)
        savePrefs(sanitized)
        writeSystemSettings(sanitized)
        HapticsControlBridge.applyChannelScales(sanitized)
        applyHardwareNodes(sanitized, HapticsNode.probe())
        HapticsSummaryProvider.notifyChanged(appContext)
        return sanitized
    }

    fun applyProfile(profile: HapticsProfile): HapticsConfig {
        val current = loadConfig()
        return applyAndSave(profile.applyTo(current))
    }

    /**
     * Cycles Quick Settings tile through Balanced -> Flagship Crisp -> Strong -> Gentle -> Muted.
     */
    fun cycleQuickTileProfile(): Pair<HapticsConfig, String> {
        val current = loadConfig()
        val caps = HapticsNode.probe()
        val activeKey = if (!current.masterEnabled) {
            "muted"
        } else {
            HapticsProfile.detectKey(current, caps)
        }
        val nextConfig = when (activeKey) {
            "muted" -> HapticsProfile.BALANCED.applyTo(current)
            HapticsProfile.BALANCED.key -> HapticsProfile.FLAGSHIP_CRISP.applyTo(current)
            HapticsProfile.FLAGSHIP_CRISP.key -> HapticsProfile.STRONG_POCKET.applyTo(current)
            HapticsProfile.STRONG_POCKET.key -> HapticsProfile.GENTLE_DESK.applyTo(current)
            HapticsProfile.GENTLE_DESK.key -> current.copy(masterEnabled = false)
            else -> HapticsProfile.BALANCED.applyTo(current)
        }
        val applied = applyAndSave(nextConfig)
        val nextKey = if (!applied.masterEnabled) "muted" else HapticsProfile.detectKey(applied, caps)
        if (applied.masterEnabled) {
            playTestEffect(HapticsTestEffect.CLICK, force = true)
        }
        return Pair(applied, nextKey)
    }

    fun resetToDefaults(): HapticsConfig {
        val defaults = HapticsConfig()
        HapticsControlBridge.clearAllScales()
        val applied = applyAndSave(defaults)
        return applied
    }

    fun saveApplyOnBootOnly(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_APPLY_ON_BOOT, enabled).apply()
    }

    private fun sanitize(c: HapticsConfig): HapticsConfig {
        val safeLvl = c.contDriveLevel.coerceIn(HapticsConfig.CONT_DRV_MIN, HapticsConfig.CONT_DRV_MAX)
        val safeOv = c.contDriveOverdrive.coerceIn(safeLvl, HapticsConfig.CONT_DRV_MAX)
        return c.copy(
            ringPercent = c.ringPercent.coerceIn(0, HapticsConfig.PCT_MAX),
            notificationPercent = c.notificationPercent.coerceIn(0, HapticsConfig.PCT_MAX),
            alarmPercent = c.alarmPercent.coerceIn(0, HapticsConfig.PCT_MAX),
            touchPercent = c.touchPercent.coerceIn(0, HapticsConfig.PCT_MAX),
            mediaPercent = c.mediaPercent.coerceIn(0, HapticsConfig.PCT_MAX),
            keyboardLevel = c.keyboardLevel.coerceIn(0, Vibrator.VIBRATION_INTENSITY_HIGH),
            hardwareFeedbackLevel = c.hardwareFeedbackLevel.coerceIn(0, Vibrator.VIBRATION_INTENSITY_HIGH),
            gestureInputLevel = c.gestureInputLevel.coerceIn(0, Vibrator.VIBRATION_INTENSITY_HIGH),
            ringtonePattern = c.ringtonePattern.coerceIn(0, HapticsConfig.CUSTOM_PATTERN_ID),
            customPatternPulse1Ms = c.customPatternPulse1Ms.coerceIn(0, HapticsConfig.CUSTOM_PULSE_MAX_MS),
            customPatternPulse2Ms = c.customPatternPulse2Ms.coerceIn(0, HapticsConfig.CUSTOM_PULSE_MAX_MS),
            customPatternPulse3Ms = c.customPatternPulse3Ms.coerceIn(0, HapticsConfig.CUSTOM_PULSE_MAX_MS),
            motorMasterPercent = c.motorMasterPercent.coerceIn(
                HapticsConfig.MOTOR_MIN_PCT,
                HapticsConfig.MOTOR_MAX_PCT,
            ),
            waveformDrivePercent = c.waveformDrivePercent.coerceIn(
                HapticsConfig.DRIVE_MIN_PCT,
                HapticsConfig.DRIVE_MAX_PCT,
            ),
            activeBrakeCycles = c.activeBrakeCycles.coerceIn(
                HapticsConfig.BRAKE_MIN,
                HapticsConfig.BRAKE_MAX,
            ),
            contDriveLevel = safeLvl,
            contDriveOverdrive = safeOv,
        )
    }

    private fun savePrefs(c: HapticsConfig) {
        prefs.edit()
            .putInt(KEY_RING_PCT, c.ringPercent)
            .putInt(KEY_NOTIF_PCT, c.notificationPercent)
            .putInt(KEY_ALARM_PCT, c.alarmPercent)
            .putInt(KEY_TOUCH_PCT, c.touchPercent)
            .putInt(KEY_MEDIA_PCT, c.mediaPercent)
            .putInt(KEY_MOTOR_MASTER_PCT, c.motorMasterPercent)
            .putInt(KEY_WAVEFORM_DRIVE_PCT, c.waveformDrivePercent)
            .putInt(KEY_ACTIVE_BRAKE, c.activeBrakeCycles)
            .putBoolean(KEY_VBAT_COMP, c.vbatCompensation)
            .putInt(KEY_CONT_DRV_LVL, c.contDriveLevel)
            .putInt(KEY_CONT_DRV_OV, c.contDriveOverdrive)
            .putBoolean(KEY_APPLY_ON_BOOT, c.applyHardwareOnBoot)
            .apply()
    }

    private fun writeSystemSettings(c: HapticsConfig) {
        val cr = appContext.contentResolver
        suppressObserver = true
        try {
            Settings.System.putInt(cr, Settings.System.VIBRATE_ON, if (c.masterEnabled) 1 else 0)

            val ringTier = HapticsConfig.percentToTier(c.ringPercent)
            val notifTier = HapticsConfig.percentToTier(c.notificationPercent)
            val alarmTier = HapticsConfig.percentToTier(c.alarmPercent)
            val touchTier = HapticsConfig.percentToTier(c.touchPercent)
            val mediaTier = HapticsConfig.percentToTier(c.mediaPercent)

            Settings.System.putInt(cr, Settings.System.RING_VIBRATION_INTENSITY, ringTier)
            Settings.System.putInt(cr, Settings.System.VIBRATE_WHEN_RINGING, if (ringTier > 0) 1 else 0)
            Settings.System.putInt(cr, Settings.System.NOTIFICATION_VIBRATION_INTENSITY, notifTier)
            Settings.System.putInt(cr, Settings.System.ALARM_VIBRATION_INTENSITY, alarmTier)
            Settings.System.putInt(cr, Settings.System.HAPTIC_FEEDBACK_ENABLED, if (touchTier > 0) 1 else 0)
            Settings.System.putInt(cr, Settings.System.HAPTIC_FEEDBACK_INTENSITY, touchTier)
            Settings.System.putInt(cr, Settings.System.MEDIA_VIBRATION_INTENSITY, mediaTier)

            Settings.System.putInt(
                cr,
                Settings.System.KEYBOARD_VIBRATION_ENABLED,
                if (c.keyboardLevel > 0) 1 else 0,
            )
            Settings.System.putInt(cr, Settings.System.KEYBOARD_VIBRATION_INTENSITY, c.keyboardLevel)
            Settings.System.putInt(
                cr,
                Settings.System.HARDWARE_HAPTIC_FEEDBACK_INTENSITY,
                c.hardwareFeedbackLevel,
            )
            Settings.System.putInt(
                cr,
                Settings.System.GESTURE_INPUT_VIBRATION_INTENSITY,
                c.gestureInputLevel,
            )

            Settings.System.putInt(cr, Settings.System.RINGTONE_VIBRATION_PATTERN, c.ringtonePattern)
            val customStr = "${c.customPatternPulse1Ms},${c.customPatternPulse2Ms},${c.customPatternPulse3Ms}"
            Settings.System.putString(cr, Settings.System.CUSTOM_RINGTONE_VIBRATION_PATTERN, customStr)

            audioManager.setRampingRingerEnabled(c.rampingRinger)
            Settings.System.putInt(cr, Settings.System.VIBRATE_ON_CONNECT, if (c.vibrateOnConnect) 1 else 0)
            Settings.System.putInt(cr, Settings.System.VIBRATE_ON_CALLWAITING, if (c.vibrateOnCallWaiting) 1 else 0)
            Settings.System.putInt(cr, Settings.System.VIBRATE_ON_DISCONNECT, if (c.vibrateOnDisconnect) 1 else 0)

            Settings.System.putInt(cr, Settings.System.FP_SUCCESS_VIBRATE, if (c.fpSuccessVibrate) 1 else 0)
            Settings.System.putInt(cr, Settings.System.FP_ERROR_VIBRATE, if (c.fpErrorVibrate) 1 else 0)
            Settings.Secure.putInt(cr, Settings.Secure.BACK_GESTURE_HAPTIC, if (c.backGestureHaptic) 1 else 0)
            Settings.Secure.putInt(cr, Settings.Secure.VOLUME_DIALOG_HAPTIC_FEEDBACK, if (c.volumeSliderHaptic) 1 else 0)
            Settings.Secure.putInt(cr, Settings.Secure.CHARGING_VIBRATION_ENABLED, if (c.chargingVibrate) 1 else 0)
            Settings.Secure.putInt(cr, Settings.Secure.DOZE_TAP_GESTURE_VIBRATE, if (c.dozeTapVibrate) 1 else 0)
            Settings.Secure.putInt(cr, Settings.Secure.DOZE_DOUBLE_TAP_GESTURE_VIBRATE, if (c.dozeDoubleTapVibrate) 1 else 0)
            Settings.Secure.putInt(cr, Settings.Secure.DOZE_PICK_UP_GESTURE_VIBRATE, if (c.dozePickupVibrate) 1 else 0)
            Settings.System.putInt(cr, Settings.System.VIBRATE_INPUT_DEVICES, if (c.vibrateInputDevices) 1 else 0)
            Settings.Secure.putInt(cr, Settings.Secure.STATUS_BAR_SHOW_VIBRATE_ICON, if (c.showVibrateIcon) 1 else 0)
        } catch (e: Exception) {
            Log.e(TAG, "Failed writing system vibration settings: ${e.message}")
        } finally {
            // Release suppression after current ContentObserver notifications drain
            mainHandler.postDelayed({ suppressObserver = false }, 80L)
        }
    }

    private fun applyHardwareNodes(c: HapticsConfig, caps: HapticsCapabilities) {
        if (caps.hasUlevel) {
            HapticsNode.writeUlevel(HapticsConfig.percentToUlevel(c.motorMasterPercent), caps)
        }
        if (caps.hasGain) {
            HapticsNode.writeGain(HapticsConfig.percentToGain(c.waveformDrivePercent), caps)
        }
        if (caps.hasBrake) {
            HapticsNode.writeBrakeCycles(c.activeBrakeCycles, caps)
        }
        if (caps.hasVbatComp) {
            HapticsNode.writeVbatComp(c.vbatCompensation, caps)
        }
        if (caps.hasContDrv) {
            HapticsNode.writeContDrv(c.contDriveLevel, c.contDriveOverdrive, caps)
        }
    }

    // ---- Tactile Preview Engine ----

    fun playChannelPreview(usage: Int, force: Boolean = false) {
        if (!vibrator.hasVibrator()) return
        val now = SystemClock.uptimeMillis()
        if (!force && now - lastPreviewUptimeMs < PREVIEW_DEBOUNCE_MS) return
        lastPreviewUptimeMs = now

        val effect = when (usage) {
            VibrationAttributes.USAGE_RINGTONE ->
                VibrationEffect.createWaveform(longArrayOf(0, 180, 90, 220), intArrayOf(0, 220, 0, 255), -1)
            VibrationAttributes.USAGE_NOTIFICATION ->
                VibrationEffect.createWaveform(longArrayOf(0, 90, 70, 110), intArrayOf(0, 210, 0, 230), -1)
            VibrationAttributes.USAGE_ALARM ->
                VibrationEffect.createWaveform(longArrayOf(0, 200, 80, 200), intArrayOf(0, 255, 0, 255), -1)
            VibrationAttributes.USAGE_MEDIA ->
                VibrationEffect.createOneShot(140, 210)
            VibrationAttributes.USAGE_IME_FEEDBACK ->
                VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK)
            VibrationAttributes.USAGE_HARDWARE_FEEDBACK ->
                VibrationEffect.createPredefined(VibrationEffect.EFFECT_HEAVY_CLICK)
            VibrationAttributes.USAGE_GESTURE_INPUT ->
                VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK)
            else ->
                VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK)
        }
        vibratePreview(effect, usage)
    }

    fun playTestEffect(effectType: HapticsTestEffect, force: Boolean = true) {
        if (!vibrator.hasVibrator()) return
        val now = SystemClock.uptimeMillis()
        if (!force && now - lastPreviewUptimeMs < PREVIEW_DEBOUNCE_MS) return
        lastPreviewUptimeMs = now

        when (effectType) {
            HapticsTestEffect.CLICK -> vibratePreview(
                VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK),
                VibrationAttributes.USAGE_TOUCH,
            )
            HapticsTestEffect.DOUBLE_CLICK -> vibratePreview(
                VibrationEffect.createPredefined(VibrationEffect.EFFECT_DOUBLE_CLICK),
                VibrationAttributes.USAGE_TOUCH,
            )
            HapticsTestEffect.TICK -> vibratePreview(
                VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK),
                VibrationAttributes.USAGE_TOUCH,
            )
            HapticsTestEffect.HEAVY_CLICK -> vibratePreview(
                VibrationEffect.createPredefined(VibrationEffect.EFFECT_HEAVY_CLICK),
                VibrationAttributes.USAGE_HARDWARE_FEEDBACK,
            )
            HapticsTestEffect.RING -> playRingtonePatternPreview(loadConfig())
            HapticsTestEffect.NOTIFICATION -> playChannelPreview(VibrationAttributes.USAGE_NOTIFICATION, true)
            HapticsTestEffect.ALARM -> playChannelPreview(VibrationAttributes.USAGE_ALARM, true)
        }
    }

    fun playRingtonePatternPreview(config: HapticsConfig) {
        if (!vibrator.hasVibrator()) return
        val (timings, amplitudes) = when (config.ringtonePattern) {
            1 -> Pair(longArrayOf(0, 500, 200, 70), intArrayOf(0, 255, 0, 255)) // dzzz-da
            2 -> Pair(longArrayOf(0, 300, 400, 300, 400, 300), intArrayOf(0, 255, 0, 255, 0, 255)) // mm-mm-mm
            3 -> Pair(longArrayOf(0, 30, 80, 30, 80, 600), intArrayOf(0, 255, 0, 255, 0, 255)) // da-da-dzzz
            4 -> Pair(longArrayOf(0, 80, 200, 600, 200, 80), intArrayOf(0, 255, 0, 255, 0, 255)) // da-dzzz-da
            5 -> {
                val p1 = config.customPatternPulse1Ms.toLong()
                val p2 = config.customPatternPulse2Ms.toLong()
                val p3 = config.customPatternPulse3Ms.toLong()
                Pair(
                    longArrayOf(0, p1, 400, p2, 400, p3),
                    intArrayOf(0, if (p1 > 0) 255 else 0, 0, if (p2 > 0) 255 else 0, 0, if (p3 > 0) 255 else 0),
                )
            }
            else -> Pair(longArrayOf(0, 800, 400), intArrayOf(0, 255, 0)) // Default
        }
        val effect = VibrationEffect.createWaveform(timings, amplitudes, -1)
        vibratePreview(effect, VibrationAttributes.USAGE_RINGTONE)
    }

    private fun vibratePreview(effect: VibrationEffect, usage: Int) {
        try {
            val attrs = VibrationAttributes.Builder()
                .setUsage(usage)
                .setFlags(
                    VibrationAttributes.FLAG_BYPASS_INTERRUPTION_POLICY,
                    VibrationAttributes.FLAG_BYPASS_INTERRUPTION_POLICY,
                )
                .build()
            vibrator.cancel()
            vibrator.vibrate(effect, attrs)
        } catch (e: Exception) {
            Log.w(TAG, "Preview vibration failed: ${e.message}")
        }
    }

    // ---- Telemetry & Async Calibration ----

    fun readTelemetry(): HapticsTelemetry {
        val caps = HapticsNode.probe()
        val hasPrebaked = vibrator.areAllEffectsSupported(VibrationEffect.EFFECT_CLICK) ==
            Vibrator.VIBRATION_EFFECT_SUPPORT_YES
        return HapticsTelemetry(
            capabilities = caps,
            controlBridgeActive = HapticsControlBridge.isActive(),
            hasAmplitudeControl = vibrator.hasAmplitudeControl(),
            hasPredefinedEffects = hasPrebaked,
            cachedF0Hz = HapticsNode.readCachedF0Hz(caps),
            calibratedF0Hz = lastCalibratedF0Hz,
            vbatMv = HapticsNode.readVbatMv(caps),
            coilResistanceMohm = lastCoilResistanceMohm,
            recoveryCount = HapticsNode.readRecoveryCount(caps),
            ulevelRaw = HapticsNode.readUlevel(caps),
            gainRaw = HapticsNode.readGain(caps),
        )
    }

    fun runAutoCalibrationAsync(onComplete: (CalibrationResult) -> Unit) {
        ioExecutor.execute {
            val result = HapticsNode.runAutoCalibration(HapticsNode.probe())
            if (result.measuredF0Hz != null) {
                lastCalibratedF0Hz = result.measuredF0Hz
            }
            mainHandler.post { onComplete(result) }
        }
    }

    fun runOscillatorCalibrationAsync(onComplete: (String?) -> Unit) {
        ioExecutor.execute {
            val result = HapticsNode.runOscillatorCalibration(HapticsNode.probe())
            mainHandler.post { onComplete(result) }
        }
    }

    fun measureCoilResistanceAsync(onComplete: (Int?) -> Unit) {
        ioExecutor.execute {
            val mohm = HapticsNode.measureLraResistanceMohm(HapticsNode.probe())
            if (mohm != null) {
                lastCoilResistanceMohm = mohm
            }
            mainHandler.post { onComplete(mohm) }
        }
    }

    private fun parseCustomPattern(raw: String?): IntArray {
        val defaults = intArrayOf(0, 800, 800)
        if (raw.isNullOrBlank()) return defaults
        val parts = raw.split(",")
        if (parts.size < 3) return defaults
        return intArrayOf(
            parts[0].trim().toIntOrNull()?.coerceIn(0, HapticsConfig.CUSTOM_PULSE_MAX_MS) ?: defaults[0],
            parts[1].trim().toIntOrNull()?.coerceIn(0, HapticsConfig.CUSTOM_PULSE_MAX_MS) ?: defaults[1],
            parts[2].trim().toIntOrNull()?.coerceIn(0, HapticsConfig.CUSTOM_PULSE_MAX_MS) ?: defaults[2],
        )
    }

    companion object {
        private const val TAG = "XiaomiParts.HapticsMgr"
        private const val PREFS_NAME = "haptics_studio_prefs"
        private const val PREVIEW_DEBOUNCE_MS = 120L

        private const val KEY_RING_PCT = "ring_pct"
        private const val KEY_NOTIF_PCT = "notif_pct"
        private const val KEY_ALARM_PCT = "alarm_pct"
        private const val KEY_TOUCH_PCT = "touch_pct"
        private const val KEY_MEDIA_PCT = "media_pct"
        private const val KEY_MOTOR_MASTER_PCT = "motor_master_pct"
        private const val KEY_WAVEFORM_DRIVE_PCT = "waveform_drive_pct"
        private const val KEY_ACTIVE_BRAKE = "active_brake"
        private const val KEY_VBAT_COMP = "vbat_comp"
        private const val KEY_CONT_DRV_LVL = "cont_drv_lvl"
        private const val KEY_CONT_DRV_OV = "cont_drv_ov"
        private const val KEY_APPLY_ON_BOOT = "apply_hw_on_boot"

        @Volatile
        private var instance: HapticsManager? = null

        fun getInstance(context: Context): HapticsManager =
            instance ?: synchronized(this) {
                instance ?: HapticsManager(context).also { instance = it }
            }
    }
}
