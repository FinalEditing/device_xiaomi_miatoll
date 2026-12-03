/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.haptics

import android.content.ComponentName
import android.os.Bundle
import android.os.VibrationAttributes
import android.os.Vibrator
import android.service.quicksettings.TileService
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.MenuHost
import androidx.core.view.MenuProvider
import androidx.lifecycle.Lifecycle
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.SwitchPreferenceCompat
import com.android.settingslib.widget.LayoutPreference
import com.android.settingslib.widget.MainSwitchPreference
import com.android.settingslib.widget.SettingsBasePreferenceFragment
import com.android.settingslib.widget.SliderPreference
import com.google.android.material.chip.Chip
import com.google.android.material.slider.LabelFormatter
import java.util.Locale
import org.lineageos.settings.R

class HapticsSettingsFragment :
    SettingsBasePreferenceFragment(),
    Preference.OnPreferenceChangeListener,
    Preference.OnPreferenceClickListener {

    private lateinit var manager: HapticsManager
    private lateinit var caps: HapticsCapabilities
    private var config: HapticsConfig = HapticsConfig()
    private var updatingUi = false
    private var calibrationBusy = false

    // Hero card views
    private var heroBadgeText: TextView? = null
    private var heroSubtitleText: TextView? = null
    private var waveformView: HapticsWaveformView? = null

    // Master & Presets
    private var masterSwitch: MainSwitchPreference? = null
    private var profilePref: ListPreference? = null

    // Per-channel continuous intensity sliders (0..150%)
    private var ringSlider: SliderPreference? = null
    private var notifSlider: SliderPreference? = null
    private var alarmSlider: SliderPreference? = null
    private var touchSlider: SliderPreference? = null
    private var mediaSlider: SliderPreference? = null

    // Per-channel discrete intensity sliders (0..3)
    private var keyboardSlider: SliderPreference? = null
    private var hardwareSlider: SliderPreference? = null
    private var gestureSlider: SliderPreference? = null

    // Calls & Ringtone patterns
    private var ringtonePatternPref: ListPreference? = null
    private var customPulse1Slider: SliderPreference? = null
    private var customPulse2Slider: SliderPreference? = null
    private var customPulse3Slider: SliderPreference? = null
    private var testCustomPatternPref: Preference? = null
    private var rampingRingerSwitch: SwitchPreferenceCompat? = null
    private var callConnectSwitch: SwitchPreferenceCompat? = null
    private var callWaitingSwitch: SwitchPreferenceCompat? = null
    private var callDisconnectSwitch: SwitchPreferenceCompat? = null

    // System events & granular haptics
    private var fpSuccessSwitch: SwitchPreferenceCompat? = null
    private var fpErrorSwitch: SwitchPreferenceCompat? = null
    private var backGestureSwitch: SwitchPreferenceCompat? = null
    private var volumeSliderSwitch: SwitchPreferenceCompat? = null
    private var chargingSwitch: SwitchPreferenceCompat? = null
    private var dozeTapSwitch: SwitchPreferenceCompat? = null
    private var dozeDoubleTapSwitch: SwitchPreferenceCompat? = null
    private var dozePickupSwitch: SwitchPreferenceCompat? = null
    private var inputDevicesSwitch: SwitchPreferenceCompat? = null
    private var vibrateIconSwitch: SwitchPreferenceCompat? = null

    // LRA hardware tuning
    private var hardwareCategory: PreferenceCategory? = null
    private var motorMasterSlider: SliderPreference? = null
    private var waveformDriveSlider: SliderPreference? = null
    private var activeBrakeSlider: SliderPreference? = null
    private var vbatCompSwitch: SwitchPreferenceCompat? = null
    private var contDrvLvlSlider: SliderPreference? = null
    private var contDrvOvSlider: SliderPreference? = null
    private var applyOnBootSwitch: SwitchPreferenceCompat? = null

    // Calibration & live diagnostics
    private var diagCategory: PreferenceCategory? = null
    private var caliF0Pref: Preference? = null
    private var caliOscPref: Preference? = null
    private var measureResistancePref: Preference? = null
    private var telemetryPref: Preference? = null

    private val pctFormatter = LabelFormatter { value ->
        val v = value.toInt()
        if (v == 0) getString(R.string.haptics_level_off) else "$v%"
    }
    private val msFormatter = LabelFormatter { value -> "${value.toInt()} ms" }
    private val intFormatter = LabelFormatter { value -> value.toInt().toString() }
    private val discreteFormatter = LabelFormatter { value -> levelLabel(value.toInt()) }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.haptics_settings, rootKey)
        manager = HapticsManager.getInstance(requireContext())
        caps = manager.capabilities

        bindHeroViews()
        bindPreferences()
        configureHardwareVisibility()
        attachListeners()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val menuHost: MenuHost = requireActivity()
        menuHost.addMenuProvider(
            object : MenuProvider {
                override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) {
                    menuInflater.inflate(R.menu.haptics_menu, menu)
                }

                override fun onMenuItemSelected(menuItem: MenuItem): Boolean {
                    return when (menuItem.itemId) {
                        R.id.action_haptics_reset -> {
                            showResetConfirmDialog()
                            true
                        }
                        else -> false
                    }
                }
            },
            viewLifecycleOwner,
            Lifecycle.State.RESUMED,
        )
    }

    override fun onResume() {
        super.onResume()
        caps = manager.capabilities
        configureHardwareVisibility()
        config = manager.loadConfig()
        refreshUi()
    }

    private fun bindHeroViews() {
        val heroPref = findPreference<LayoutPreference>(KEY_HERO) ?: return
        heroBadgeText = heroPref.findViewById(R.id.haptics_hero_badge)
        heroSubtitleText = heroPref.findViewById(R.id.haptics_hero_subtitle)
        waveformView = heroPref.findViewById(R.id.haptics_waveform_view)

        bindTestChip(heroPref, R.id.chip_test_click, HapticsTestEffect.CLICK, 0.70f)
        bindTestChip(heroPref, R.id.chip_test_double, HapticsTestEffect.DOUBLE_CLICK, 0.85f)
        bindTestChip(heroPref, R.id.chip_test_tick, HapticsTestEffect.TICK, 0.45f)
        bindTestChip(heroPref, R.id.chip_test_heavy, HapticsTestEffect.HEAVY_CLICK, 1.05f)
        bindTestChip(heroPref, R.id.chip_test_ring, HapticsTestEffect.RING, 1.15f)
        bindTestChip(heroPref, R.id.chip_test_notif, HapticsTestEffect.NOTIFICATION, 0.90f)
        bindTestChip(heroPref, R.id.chip_test_alarm, HapticsTestEffect.ALARM, 1.25f)
    }

    private fun bindTestChip(
        heroPref: LayoutPreference,
        chipId: Int,
        effect: HapticsTestEffect,
        visualStrength: Float,
    ) {
        heroPref.findViewById<Chip>(chipId)?.setOnClickListener {
            if (!config.masterEnabled) {
                Toast.makeText(
                    requireContext(),
                    R.string.haptics_master_off_toast,
                    Toast.LENGTH_SHORT,
                ).show()
                return@setOnClickListener
            }
            manager.playTestEffect(effect, force = true)
            waveformView?.triggerPulse(visualStrength * (config.motorMasterPercent / 100f))
        }
    }

    private fun bindPreferences() {
        masterSwitch = findPreference(KEY_MASTER)
        profilePref = findPreference(KEY_PROFILE)

        ringSlider = findPreference(KEY_RING)
        notifSlider = findPreference(KEY_NOTIF)
        alarmSlider = findPreference(KEY_ALARM)
        touchSlider = findPreference(KEY_TOUCH)
        mediaSlider = findPreference(KEY_MEDIA)

        keyboardSlider = findPreference(KEY_KEYBOARD)
        hardwareSlider = findPreference(KEY_HARDWARE_FB)
        gestureSlider = findPreference(KEY_GESTURE_INPUT)

        ringtonePatternPref = findPreference(KEY_RINGTONE_PATTERN)
        customPulse1Slider = findPreference(KEY_CUSTOM_PULSE_1)
        customPulse2Slider = findPreference(KEY_CUSTOM_PULSE_2)
        customPulse3Slider = findPreference(KEY_CUSTOM_PULSE_3)
        testCustomPatternPref = findPreference(KEY_TEST_CUSTOM_PATTERN)
        rampingRingerSwitch = findPreference(KEY_RAMPING_RINGER)
        callConnectSwitch = findPreference(KEY_CALL_CONNECT)
        callWaitingSwitch = findPreference(KEY_CALL_WAITING)
        callDisconnectSwitch = findPreference(KEY_CALL_DISCONNECT)

        fpSuccessSwitch = findPreference(KEY_FP_SUCCESS)
        fpErrorSwitch = findPreference(KEY_FP_ERROR)
        backGestureSwitch = findPreference(KEY_BACK_GESTURE)
        volumeSliderSwitch = findPreference(KEY_VOLUME_SLIDER)
        chargingSwitch = findPreference(KEY_CHARGING)
        dozeTapSwitch = findPreference(KEY_DOZE_TAP)
        dozeDoubleTapSwitch = findPreference(KEY_DOZE_DOUBLE_TAP)
        dozePickupSwitch = findPreference(KEY_DOZE_PICKUP)
        inputDevicesSwitch = findPreference(KEY_INPUT_DEVICES)
        vibrateIconSwitch = findPreference(KEY_VIBRATE_ICON)

        hardwareCategory = findPreference(KEY_CAT_HARDWARE)
        motorMasterSlider = findPreference(KEY_MOTOR_MASTER)
        waveformDriveSlider = findPreference(KEY_WAVEFORM_DRIVE)
        activeBrakeSlider = findPreference(KEY_ACTIVE_BRAKE)
        vbatCompSwitch = findPreference(KEY_VBAT_COMP)
        contDrvLvlSlider = findPreference(KEY_CONT_DRV_LVL)
        contDrvOvSlider = findPreference(KEY_CONT_DRV_OV)
        applyOnBootSwitch = findPreference(KEY_APPLY_ON_BOOT)

        diagCategory = findPreference(KEY_CAT_DIAGNOSTICS)
        caliF0Pref = findPreference(KEY_CALI_F0)
        caliOscPref = findPreference(KEY_CALI_OSC)
        measureResistancePref = findPreference(KEY_MEASURE_RESISTANCE)
        telemetryPref = findPreference(KEY_TELEMETRY)

        listOfNotNull(ringSlider, notifSlider, alarmSlider, touchSlider, mediaSlider).forEach { s ->
            s.sliderIncrement = 1
            s.updatesContinuously = true
            s.showSliderValue = true
            s.setLabelFormater(pctFormatter)
        }

        listOfNotNull(keyboardSlider, hardwareSlider, gestureSlider).forEach { s ->
            s.sliderIncrement = 1
            s.updatesContinuously = false
            s.showSliderValue = false
            s.setLabelFormater(discreteFormatter)
        }

        listOfNotNull(customPulse1Slider, customPulse2Slider, customPulse3Slider).forEach { s ->
            s.sliderIncrement = 50
            s.updatesContinuously = true
            s.showSliderValue = true
            s.setLabelFormater(msFormatter)
        }

        motorMasterSlider?.apply {
            sliderIncrement = 1
            updatesContinuously = true
            showSliderValue = true
            setLabelFormater(pctFormatter)
        }
        waveformDriveSlider?.apply {
            sliderIncrement = 5
            updatesContinuously = true
            showSliderValue = true
            setLabelFormater(pctFormatter)
        }
        activeBrakeSlider?.apply {
            sliderIncrement = 1
            updatesContinuously = true
            showSliderValue = true
            setLabelFormater(intFormatter)
        }
        listOfNotNull(contDrvLvlSlider, contDrvOvSlider).forEach { s ->
            s.sliderIncrement = 1
            s.updatesContinuously = true
            s.showSliderValue = true
            s.setLabelFormater(intFormatter)
        }
    }

    private fun configureHardwareVisibility() {
        motorMasterSlider?.isVisible = caps.hasUlevel
        waveformDriveSlider?.isVisible = caps.hasGain
        activeBrakeSlider?.isVisible = caps.hasBrake
        vbatCompSwitch?.isVisible = caps.hasVbatComp
        contDrvLvlSlider?.isVisible = caps.hasContDrv
        contDrvOvSlider?.isVisible = caps.hasContDrv
        applyOnBootSwitch?.isVisible = caps.hasHardwareTuning
        hardwareCategory?.isVisible = caps.hasHardwareTuning

        caliF0Pref?.isVisible = caps.hasCali
        caliOscPref?.isVisible = caps.hasOscCali
        measureResistancePref?.isVisible = caps.hasLraResistance
        diagCategory?.isVisible = true
    }

    private fun attachListeners() {
        listOfNotNull<Preference>(
            masterSwitch,
            profilePref,
            ringSlider,
            notifSlider,
            alarmSlider,
            touchSlider,
            mediaSlider,
            keyboardSlider,
            hardwareSlider,
            gestureSlider,
            ringtonePatternPref,
            customPulse1Slider,
            customPulse2Slider,
            customPulse3Slider,
            rampingRingerSwitch,
            callConnectSwitch,
            callWaitingSwitch,
            callDisconnectSwitch,
            fpSuccessSwitch,
            fpErrorSwitch,
            backGestureSwitch,
            volumeSliderSwitch,
            chargingSwitch,
            dozeTapSwitch,
            dozeDoubleTapSwitch,
            dozePickupSwitch,
            inputDevicesSwitch,
            vibrateIconSwitch,
            motorMasterSlider,
            waveformDriveSlider,
            activeBrakeSlider,
            vbatCompSwitch,
            contDrvLvlSlider,
            contDrvOvSlider,
            applyOnBootSwitch,
        ).forEach { it.onPreferenceChangeListener = this }

        testCustomPatternPref?.onPreferenceClickListener = this
        caliF0Pref?.onPreferenceClickListener = this
        caliOscPref?.onPreferenceClickListener = this
        measureResistancePref?.onPreferenceClickListener = this
    }

    override fun onPreferenceChange(preference: Preference, newValue: Any?): Boolean {
        if (updatingUi) return true

        when (preference.key) {
            KEY_MASTER -> {
                val enabled = newValue as? Boolean ?: return false
                config = manager.applyAndSave(config.copy(masterEnabled = enabled))
                if (enabled) {
                    manager.playTestEffect(HapticsTestEffect.CLICK, force = true)
                    waveformView?.triggerPulse(0.85f)
                }
                refreshUi()
                requestTileUpdate()
                return true
            }

            KEY_PROFILE -> {
                val key = newValue as? String ?: return false
                val profile = HapticsProfile.fromKey(key) ?: return true
                config = manager.applyProfile(profile)
                manager.playTestEffect(HapticsTestEffect.DOUBLE_CLICK, force = true)
                waveformView?.triggerPulse(config.motorMasterPercent / 100f)
                refreshUi()
                requestTileUpdate()
                return true
            }

            KEY_RING -> {
                val pct = newValue as? Int ?: return false
                config = manager.applyAndSave(config.copy(ringPercent = pct))
                if (pct > 0) {
                    manager.playChannelPreview(VibrationAttributes.USAGE_RINGTONE)
                    waveformView?.triggerPulse(pct / 100f)
                }
                updateDynamicTexts()
                return true
            }

            KEY_NOTIF -> {
                val pct = newValue as? Int ?: return false
                config = manager.applyAndSave(config.copy(notificationPercent = pct))
                if (pct > 0) {
                    manager.playChannelPreview(VibrationAttributes.USAGE_NOTIFICATION)
                    waveformView?.triggerPulse(pct / 100f)
                }
                updateDynamicTexts()
                return true
            }

            KEY_ALARM -> {
                val pct = newValue as? Int ?: return false
                config = manager.applyAndSave(config.copy(alarmPercent = pct))
                if (pct > 0) {
                    manager.playChannelPreview(VibrationAttributes.USAGE_ALARM)
                    waveformView?.triggerPulse(pct / 100f)
                }
                updateDynamicTexts()
                return true
            }

            KEY_TOUCH -> {
                val pct = newValue as? Int ?: return false
                config = manager.applyAndSave(config.copy(touchPercent = pct))
                if (pct > 0) {
                    manager.playChannelPreview(VibrationAttributes.USAGE_TOUCH)
                    waveformView?.triggerPulse(pct / 100f)
                }
                updateDynamicTexts()
                return true
            }

            KEY_MEDIA -> {
                val pct = newValue as? Int ?: return false
                config = manager.applyAndSave(config.copy(mediaPercent = pct))
                if (pct > 0) {
                    manager.playChannelPreview(VibrationAttributes.USAGE_MEDIA)
                    waveformView?.triggerPulse(pct / 100f)
                }
                updateDynamicTexts()
                return true
            }

            KEY_KEYBOARD -> {
                val level = newValue as? Int ?: return false
                config = manager.applyAndSave(config.copy(keyboardLevel = level))
                if (level > 0) {
                    manager.playChannelPreview(VibrationAttributes.USAGE_IME_FEEDBACK, force = true)
                    waveformView?.triggerPulse(level / 3f)
                }
                updateDynamicTexts()
                return true
            }

            KEY_HARDWARE_FB -> {
                val level = newValue as? Int ?: return false
                config = manager.applyAndSave(config.copy(hardwareFeedbackLevel = level))
                if (level > 0) {
                    manager.playChannelPreview(VibrationAttributes.USAGE_HARDWARE_FEEDBACK, force = true)
                    waveformView?.triggerPulse(level / 3f)
                }
                updateDynamicTexts()
                return true
            }

            KEY_GESTURE_INPUT -> {
                val level = newValue as? Int ?: return false
                config = manager.applyAndSave(config.copy(gestureInputLevel = level))
                if (level > 0) {
                    manager.playChannelPreview(VibrationAttributes.USAGE_GESTURE_INPUT, force = true)
                    waveformView?.triggerPulse(level / 3f)
                }
                updateDynamicTexts()
                return true
            }

            KEY_RINGTONE_PATTERN -> {
                val pattern = (newValue as? String)?.toIntOrNull() ?: return false
                config = manager.applyAndSave(config.copy(ringtonePattern = pattern))
                manager.playRingtonePatternPreview(config)
                waveformView?.triggerPulse(1.05f)
                refreshUi()
                return true
            }

            KEY_CUSTOM_PULSE_1 -> {
                val ms = newValue as? Int ?: return false
                config = manager.applyAndSave(config.copy(customPatternPulse1Ms = ms))
                updateDynamicTexts()
                return true
            }

            KEY_CUSTOM_PULSE_2 -> {
                val ms = newValue as? Int ?: return false
                config = manager.applyAndSave(config.copy(customPatternPulse2Ms = ms))
                updateDynamicTexts()
                return true
            }

            KEY_CUSTOM_PULSE_3 -> {
                val ms = newValue as? Int ?: return false
                config = manager.applyAndSave(config.copy(customPatternPulse3Ms = ms))
                updateDynamicTexts()
                return true
            }

            KEY_RAMPING_RINGER -> {
                val enabled = newValue as? Boolean ?: return false
                config = manager.applyAndSave(config.copy(rampingRinger = enabled))
                if (enabled) manager.playChannelPreview(VibrationAttributes.USAGE_RINGTONE, force = true)
                return true
            }

            KEY_CALL_CONNECT -> {
                config = manager.applyAndSave(config.copy(vibrateOnConnect = (newValue as? Boolean) ?: true))
                return true
            }

            KEY_CALL_WAITING -> {
                config = manager.applyAndSave(config.copy(vibrateOnCallWaiting = (newValue as? Boolean) ?: true))
                return true
            }

            KEY_CALL_DISCONNECT -> {
                config = manager.applyAndSave(config.copy(vibrateOnDisconnect = (newValue as? Boolean) ?: true))
                return true
            }

            KEY_FP_SUCCESS -> {
                config = manager.applyAndSave(config.copy(fpSuccessVibrate = (newValue as? Boolean) ?: true))
                return true
            }

            KEY_FP_ERROR -> {
                config = manager.applyAndSave(config.copy(fpErrorVibrate = (newValue as? Boolean) ?: true))
                return true
            }

            KEY_BACK_GESTURE -> {
                config = manager.applyAndSave(config.copy(backGestureHaptic = (newValue as? Boolean) ?: true))
                return true
            }

            KEY_VOLUME_SLIDER -> {
                config = manager.applyAndSave(config.copy(volumeSliderHaptic = (newValue as? Boolean) ?: true))
                return true
            }

            KEY_CHARGING -> {
                config = manager.applyAndSave(config.copy(chargingVibrate = (newValue as? Boolean) ?: true))
                return true
            }

            KEY_DOZE_TAP -> {
                config = manager.applyAndSave(config.copy(dozeTapVibrate = (newValue as? Boolean) ?: true))
                return true
            }

            KEY_DOZE_DOUBLE_TAP -> {
                config = manager.applyAndSave(config.copy(dozeDoubleTapVibrate = (newValue as? Boolean) ?: true))
                return true
            }

            KEY_DOZE_PICKUP -> {
                config = manager.applyAndSave(config.copy(dozePickupVibrate = (newValue as? Boolean) ?: true))
                return true
            }

            KEY_INPUT_DEVICES -> {
                config = manager.applyAndSave(config.copy(vibrateInputDevices = (newValue as? Boolean) ?: false))
                return true
            }

            KEY_VIBRATE_ICON -> {
                config = manager.applyAndSave(config.copy(showVibrateIcon = (newValue as? Boolean) ?: false))
                return true
            }

            KEY_MOTOR_MASTER -> {
                val pct = newValue as? Int ?: return false
                config = manager.applyAndSave(config.copy(motorMasterPercent = pct))
                manager.playChannelPreview(VibrationAttributes.USAGE_TOUCH)
                waveformView?.setMotorParameters(config.masterEnabled, pct / 100f, config.activeBrakeCycles)
                waveformView?.triggerPulse(pct / 100f)
                updateDynamicTexts()
                requestTileUpdate()
                return true
            }

            KEY_WAVEFORM_DRIVE -> {
                val pct = newValue as? Int ?: return false
                config = manager.applyAndSave(config.copy(waveformDrivePercent = pct))
                manager.playChannelPreview(VibrationAttributes.USAGE_MEDIA)
                waveformView?.triggerPulse((pct / 120f).coerceIn(0.3f, 1.35f))
                updateDynamicTexts()
                return true
            }

            KEY_ACTIVE_BRAKE -> {
                val brake = newValue as? Int ?: return false
                config = manager.applyAndSave(config.copy(activeBrakeCycles = brake))
                manager.playTestEffect(HapticsTestEffect.CLICK, force = false)
                waveformView?.setMotorParameters(
                    config.masterEnabled,
                    config.motorMasterPercent / 100f,
                    brake,
                )
                waveformView?.triggerPulse(0.95f)
                updateDynamicTexts()
                return true
            }

            KEY_VBAT_COMP -> {
                val enabled = newValue as? Boolean ?: return false
                config = manager.applyAndSave(config.copy(vbatCompensation = enabled))
                updateDynamicTexts()
                return true
            }

            KEY_CONT_DRV_LVL -> {
                val lvl = newValue as? Int ?: return false
                val newOv = maxOf(config.contDriveOverdrive, lvl)
                config = manager.applyAndSave(
                    config.copy(contDriveLevel = lvl, contDriveOverdrive = newOv),
                )
                refreshUi()
                return true
            }

            KEY_CONT_DRV_OV -> {
                val ov = newValue as? Int ?: return false
                val clampedOv = maxOf(ov, config.contDriveLevel)
                config = manager.applyAndSave(config.copy(contDriveOverdrive = clampedOv))
                refreshUi()
                return true
            }

            KEY_APPLY_ON_BOOT -> {
                val enabled = newValue as? Boolean ?: return false
                config = config.copy(applyHardwareOnBoot = enabled)
                manager.saveApplyOnBootOnly(enabled)
                return true
            }
        }
        return false
    }

    override fun onPreferenceClick(preference: Preference): Boolean {
        when (preference.key) {
            KEY_TEST_CUSTOM_PATTERN -> {
                manager.playRingtonePatternPreview(config)
                waveformView?.triggerPulse(1.1f)
                return true
            }

            KEY_CALI_F0 -> {
                if (!calibrationBusy) {
                    showCalibrationConfirmDialog()
                }
                return true
            }

            KEY_CALI_OSC -> {
                if (!calibrationBusy) {
                    runOscCalibration()
                }
                return true
            }

            KEY_MEASURE_RESISTANCE -> {
                if (!calibrationBusy) {
                    runCoilResistanceCheck()
                }
                return true
            }
        }
        return false
    }

    private fun refreshUi() {
        updatingUi = true
        try {
            val active = config.masterEnabled
            masterSwitch?.isChecked = active

            updateSliderSafe(ringSlider, 0, HapticsConfig.PCT_MAX, config.ringPercent, 1)
            updateSliderSafe(notifSlider, 0, HapticsConfig.PCT_MAX, config.notificationPercent, 1)
            updateSliderSafe(alarmSlider, 0, HapticsConfig.PCT_MAX, config.alarmPercent, 1)
            updateSliderSafe(touchSlider, 0, HapticsConfig.PCT_MAX, config.touchPercent, 1)
            updateSliderSafe(mediaSlider, 0, HapticsConfig.PCT_MAX, config.mediaPercent, 1)

            updateSliderSafe(keyboardSlider, 0, Vibrator.VIBRATION_INTENSITY_HIGH, config.keyboardLevel, 1)
            updateSliderSafe(hardwareSlider, 0, Vibrator.VIBRATION_INTENSITY_HIGH, config.hardwareFeedbackLevel, 1)
            updateSliderSafe(gestureSlider, 0, Vibrator.VIBRATION_INTENSITY_HIGH, config.gestureInputLevel, 1)

            ringtonePatternPref?.value = config.ringtonePattern.toString()
            val showCustom = config.ringtonePattern == HapticsConfig.CUSTOM_PATTERN_ID
            customPulse1Slider?.isVisible = showCustom
            customPulse2Slider?.isVisible = showCustom
            customPulse3Slider?.isVisible = showCustom
            testCustomPatternPref?.isVisible = showCustom
            updateSliderSafe(customPulse1Slider, 0, HapticsConfig.CUSTOM_PULSE_MAX_MS, config.customPatternPulse1Ms, 50)
            updateSliderSafe(customPulse2Slider, 0, HapticsConfig.CUSTOM_PULSE_MAX_MS, config.customPatternPulse2Ms, 50)
            updateSliderSafe(customPulse3Slider, 0, HapticsConfig.CUSTOM_PULSE_MAX_MS, config.customPatternPulse3Ms, 50)

            rampingRingerSwitch?.isChecked = config.rampingRinger
            callConnectSwitch?.isChecked = config.vibrateOnConnect
            callWaitingSwitch?.isChecked = config.vibrateOnCallWaiting
            callDisconnectSwitch?.isChecked = config.vibrateOnDisconnect

            fpSuccessSwitch?.isChecked = config.fpSuccessVibrate
            fpErrorSwitch?.isChecked = config.fpErrorVibrate
            backGestureSwitch?.isChecked = config.backGestureHaptic
            volumeSliderSwitch?.isChecked = config.volumeSliderHaptic
            chargingSwitch?.isChecked = config.chargingVibrate
            dozeTapSwitch?.isChecked = config.dozeTapVibrate
            dozeDoubleTapSwitch?.isChecked = config.dozeDoubleTapVibrate
            dozePickupSwitch?.isChecked = config.dozePickupVibrate
            inputDevicesSwitch?.isChecked = config.vibrateInputDevices
            vibrateIconSwitch?.isChecked = config.showVibrateIcon

            updateSliderSafe(
                motorMasterSlider,
                HapticsConfig.MOTOR_MIN_PCT,
                HapticsConfig.MOTOR_MAX_PCT,
                config.motorMasterPercent,
                1,
            )
            updateSliderSafe(
                waveformDriveSlider,
                HapticsConfig.DRIVE_MIN_PCT,
                HapticsConfig.DRIVE_MAX_PCT,
                config.waveformDrivePercent,
                5,
            )
            updateSliderSafe(
                activeBrakeSlider,
                HapticsConfig.BRAKE_MIN,
                HapticsConfig.BRAKE_MAX,
                config.activeBrakeCycles,
                1,
            )
            vbatCompSwitch?.isChecked = config.vbatCompensation
            updateSliderSafe(
                contDrvLvlSlider,
                HapticsConfig.CONT_DRV_MIN,
                HapticsConfig.CONT_DRV_MAX,
                config.contDriveLevel,
                1,
            )
            updateSliderSafe(
                contDrvOvSlider,
                config.contDriveLevel,
                HapticsConfig.CONT_DRV_MAX,
                config.contDriveOverdrive,
                1,
            )
            applyOnBootSwitch?.isChecked = config.applyHardwareOnBoot

            // Enable/disable dependent controls cleanly when Master Switch is off
            listOfNotNull<Preference>(
                profilePref,
                ringSlider,
                notifSlider,
                alarmSlider,
                touchSlider,
                mediaSlider,
                keyboardSlider,
                hardwareSlider,
                gestureSlider,
                ringtonePatternPref,
                customPulse1Slider,
                customPulse2Slider,
                customPulse3Slider,
                testCustomPatternPref,
                callConnectSwitch,
                callWaitingSwitch,
                callDisconnectSwitch,
                fpSuccessSwitch,
                fpErrorSwitch,
                backGestureSwitch,
                volumeSliderSwitch,
                chargingSwitch,
                dozeTapSwitch,
                dozeDoubleTapSwitch,
                dozePickupSwitch,
                inputDevicesSwitch,
                motorMasterSlider,
                waveformDriveSlider,
                activeBrakeSlider,
                vbatCompSwitch,
                contDrvLvlSlider,
                contDrvOvSlider,
            ).forEach { it.isEnabled = active }

            rampingRingerSwitch?.isEnabled = active && config.ringPercent > 0
            vibrateIconSwitch?.isEnabled = true
            applyOnBootSwitch?.isEnabled = true

            waveformView?.setMotorParameters(
                active,
                config.motorMasterPercent / 100f,
                config.activeBrakeCycles,
            )

            updateDynamicTextsInternal()
        } finally {
            updatingUi = false
        }
    }

    private fun updateDynamicTexts() {
        updatingUi = true
        try {
            updateDynamicTextsInternal()
        } finally {
            updatingUi = false
        }
    }

    private fun updateDynamicTextsInternal() {
        val telemetry = manager.readTelemetry()

        val matchedProfileKey = HapticsProfile.detectKey(config, caps)
        profilePref?.value = matchedProfileKey

        ringSlider?.summary = formatChannelSummary(config.ringPercent)
        notifSlider?.summary = formatChannelSummary(config.notificationPercent)
        alarmSlider?.summary = formatChannelSummary(config.alarmPercent)
        touchSlider?.summary = formatChannelSummary(config.touchPercent)
        mediaSlider?.summary = formatChannelSummary(config.mediaPercent)
        rampingRingerSwitch?.isEnabled = config.masterEnabled && config.ringPercent > 0

        keyboardSlider?.summary = levelLabel(config.keyboardLevel)
        hardwareSlider?.summary = levelLabel(config.hardwareFeedbackLevel)
        gestureSlider?.summary = levelLabel(config.gestureInputLevel)

        customPulse1Slider?.summary = getString(R.string.haptics_ms_fmt, config.customPatternPulse1Ms)
        customPulse2Slider?.summary = getString(R.string.haptics_ms_fmt, config.customPatternPulse2Ms)
        customPulse3Slider?.summary = getString(R.string.haptics_ms_fmt, config.customPatternPulse3Ms)

        motorMasterSlider?.summary = getString(
            R.string.haptics_motor_master_summary_fmt,
            config.motorMasterPercent,
            HapticsConfig.percentToUlevel(config.motorMasterPercent),
            HapticsNode.ULEVEL_MAX,
        )
        waveformDriveSlider?.summary = getString(
            R.string.haptics_waveform_drive_summary_fmt,
            config.waveformDrivePercent,
            HapticsConfig.percentToGain(config.waveformDrivePercent),
        )
        activeBrakeSlider?.summary = formatBrakeSummary(config.activeBrakeCycles)
        contDrvLvlSlider?.summary = getString(R.string.haptics_cont_drv_val_fmt, config.contDriveLevel)
        contDrvOvSlider?.summary = getString(R.string.haptics_cont_drv_val_fmt, config.contDriveOverdrive)

        // Hero badge & subtitle
        val chipLabel = chipDisplayName(telemetry.capabilities.chip)
        val f0Hz = telemetry.calibratedF0Hz ?: telemetry.cachedF0Hz
        val f0Text = if (f0Hz != null) {
            String.format(Locale.US, "%.1f Hz", f0Hz)
        } else {
            getString(R.string.haptics_f0_nominal)
        }
        heroBadgeText?.text = if (!config.masterEnabled) {
            getString(R.string.haptics_hero_badge_muted, chipLabel)
        } else {
            getString(
                R.string.haptics_hero_badge_active_fmt,
                chipLabel,
                f0Text,
                config.motorMasterPercent,
            )
        }
        heroSubtitleText?.text = if (telemetry.controlBridgeActive) {
            getString(R.string.haptics_hero_subtitle_continuous)
        } else {
            getString(R.string.haptics_hero_subtitle_standard)
        }

        // Telemetry card
        telemetryPref?.summary = buildTelemetrySummary(telemetry)
    }

    private fun buildTelemetrySummary(t: HapticsTelemetry): String {
        val lines = mutableListOf<String>()
        val chipName = chipDisplayName(t.capabilities.chip)
        val bridgeStatus = if (t.controlBridgeActive) {
            getString(R.string.haptics_bridge_active)
        } else {
            getString(R.string.haptics_bridge_fallback)
        }
        lines += "$chipName • $bridgeStatus"

        val f0Hz = t.calibratedF0Hz ?: t.cachedF0Hz
        val metrics = mutableListOf<String>()
        if (f0Hz != null) {
            metrics += getString(
                R.string.haptics_diag_f0_fmt,
                String.format(Locale.US, "%.1f", f0Hz),
            )
        }
        t.vbatMv?.let { mv ->
            metrics += getString(R.string.haptics_diag_vbat_fmt, mv)
        }
        t.coilResistanceMohm?.let { mohm ->
            metrics += getString(
                R.string.haptics_diag_coil_fmt,
                String.format(Locale.US, "%.2f", mohm / 1000f),
            )
        }
        if (metrics.isNotEmpty()) {
            lines += metrics.joinToString(" • ")
        }

        val halFlags = mutableListOf<String>()
        if (t.hasAmplitudeControl) halFlags += getString(R.string.haptics_hal_amp)
        if (t.hasPredefinedEffects) halFlags += getString(R.string.haptics_hal_effects)
        t.recoveryCount?.let { count ->
            halFlags += getString(R.string.haptics_diag_recover_fmt, count)
        }
        if (halFlags.isNotEmpty()) {
            lines += halFlags.joinToString(" • ")
        }
        return lines.joinToString("\n")
    }

    private fun chipDisplayName(chip: HapticsChip): String = when (chip) {
        HapticsChip.AW8624 -> getString(R.string.haptics_chip_aw8624)
        HapticsChip.DRV2624 -> getString(R.string.haptics_chip_drv2624)
        HapticsChip.GENERIC_HAL_ONLY -> getString(R.string.haptics_chip_generic)
    }

    private fun formatChannelSummary(percent: Int): String = when {
        percent <= 0 -> getString(R.string.haptics_level_off)
        percent < 40 -> getString(R.string.haptics_channel_pct_tier_fmt, percent, getString(R.string.haptics_level_low))
        percent < 80 -> getString(R.string.haptics_channel_pct_tier_fmt, percent, getString(R.string.haptics_level_medium))
        percent <= 100 -> getString(R.string.haptics_channel_pct_tier_fmt, percent, getString(R.string.haptics_level_high))
        else -> getString(R.string.haptics_channel_pct_boost_fmt, percent)
    }

    private fun formatBrakeSummary(cycles: Int): String {
        val label = when {
            cycles <= 1 -> getString(R.string.haptics_brake_soft)
            cycles <= 4 -> getString(R.string.haptics_brake_balanced)
            else -> getString(R.string.haptics_brake_crisp)
        }
        return getString(R.string.haptics_brake_summary_fmt, cycles, label)
    }

    private fun levelLabel(level: Int): String = when (level) {
        Vibrator.VIBRATION_INTENSITY_OFF -> getString(R.string.haptics_level_off)
        Vibrator.VIBRATION_INTENSITY_LOW -> getString(R.string.haptics_level_low)
        Vibrator.VIBRATION_INTENSITY_MEDIUM -> getString(R.string.haptics_level_medium)
        else -> getString(R.string.haptics_level_high)
    }

    private fun updateSliderSafe(
        slider: SliderPreference?,
        min: Int,
        max: Int,
        value: Int,
        step: Int,
    ) {
        if (slider == null) return
        val safeMax = maxOf(max, min + step)
        val rawClamped = value.coerceIn(min, safeMax)
        val snapped = if (step > 1) {
            min + (((rawClamped - min) + step / 2) / step) * step
        } else {
            rawClamped
        }.coerceIn(min, safeMax)

        if (slider.max != safeMax) {
            slider.max = safeMax
        }
        if (slider.min != min) {
            if (slider.value < min) {
                slider.value = snapped
            }
            slider.min = min
        }
        slider.value = snapped
    }

    private fun showCalibrationConfirmDialog() {
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.haptics_cali_f0_title)
            .setMessage(R.string.haptics_cali_f0_confirm_msg)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.haptics_cali_start) { _, _ ->
                runAutoCalibration()
            }
            .show()
    }

    private fun runAutoCalibration() {
        calibrationBusy = true
        setCalibrationPrefsEnabled(false)
        caliF0Pref?.summary = getString(R.string.haptics_cali_running)
        waveformView?.triggerPulse(1.2f)

        manager.runAutoCalibrationAsync { result ->
            calibrationBusy = false
            if (!isAdded) return@runAutoCalibrationAsync
            setCalibrationPrefsEnabled(true)
            if (result.success) {
                val msg = if (result.measuredF0Hz != null) {
                    getString(
                        R.string.haptics_cali_f0_done_fmt,
                        String.format(Locale.US, "%.1f", result.measuredF0Hz),
                    )
                } else {
                    getString(R.string.haptics_cali_done_generic)
                }
                caliF0Pref?.summary = msg
                Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
            } else {
                caliF0Pref?.summary = getString(R.string.haptics_cali_failed)
                Toast.makeText(requireContext(), R.string.haptics_cali_failed, Toast.LENGTH_SHORT).show()
            }
            updateDynamicTexts()
        }
    }

    private fun runOscCalibration() {
        calibrationBusy = true
        setCalibrationPrefsEnabled(false)
        caliOscPref?.summary = getString(R.string.haptics_cali_running)
        manager.runOscillatorCalibrationAsync { trim ->
            calibrationBusy = false
            if (!isAdded) return@runOscillatorCalibrationAsync
            setCalibrationPrefsEnabled(true)
            val msg = if (trim != null) {
                getString(R.string.haptics_cali_osc_done_fmt, trim)
            } else {
                getString(R.string.haptics_cali_failed)
            }
            caliOscPref?.summary = msg
            Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
            updateDynamicTexts()
        }
    }

    private fun runCoilResistanceCheck() {
        calibrationBusy = true
        setCalibrationPrefsEnabled(false)
        measureResistancePref?.summary = getString(R.string.haptics_diag_measuring)
        manager.measureCoilResistanceAsync { mohm ->
            calibrationBusy = false
            if (!isAdded) return@measureCoilResistanceAsync
            setCalibrationPrefsEnabled(true)
            val msg = if (mohm != null) {
                getString(
                    R.string.haptics_diag_coil_result_fmt,
                    String.format(Locale.US, "%.2f", mohm / 1000f),
                    mohm,
                )
            } else {
                getString(R.string.haptics_cali_failed)
            }
            measureResistancePref?.summary = msg
            updateDynamicTexts()
        }
    }

    private fun setCalibrationPrefsEnabled(enabled: Boolean) {
        caliF0Pref?.isEnabled = enabled
        caliOscPref?.isEnabled = enabled
        measureResistancePref?.isEnabled = enabled
    }

    private fun showResetConfirmDialog() {
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.haptics_reset_title)
            .setMessage(R.string.haptics_reset_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.haptics_reset_confirm) { _, _ ->
                config = manager.resetToDefaults()
                refreshUi()
                requestTileUpdate()
                manager.playTestEffect(HapticsTestEffect.CLICK, force = true)
                Toast.makeText(requireContext(), R.string.haptics_reset_done, Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun requestTileUpdate() {
        val ctx = context ?: return
        TileService.requestListeningState(
            ctx,
            ComponentName(ctx, HapticsTileService::class.java),
        )
    }

    companion object {
        private const val KEY_HERO = "haptics_hero"
        private const val KEY_MASTER = "haptics_master"
        private const val KEY_PROFILE = "haptics_profile"

        private const val KEY_RING = "haptics_ring"
        private const val KEY_NOTIF = "haptics_notification"
        private const val KEY_ALARM = "haptics_alarm"
        private const val KEY_TOUCH = "haptics_touch"
        private const val KEY_MEDIA = "haptics_media"
        private const val KEY_KEYBOARD = "haptics_keyboard"
        private const val KEY_HARDWARE_FB = "haptics_hardware"
        private const val KEY_GESTURE_INPUT = "haptics_gesture"

        private const val KEY_RINGTONE_PATTERN = "haptics_ringtone_pattern"
        private const val KEY_CUSTOM_PULSE_1 = "haptics_custom_pulse_1"
        private const val KEY_CUSTOM_PULSE_2 = "haptics_custom_pulse_2"
        private const val KEY_CUSTOM_PULSE_3 = "haptics_custom_pulse_3"
        private const val KEY_TEST_CUSTOM_PATTERN = "haptics_test_custom_pattern"
        private const val KEY_RAMPING_RINGER = "haptics_ramping_ringer"
        private const val KEY_CALL_CONNECT = "haptics_call_connect"
        private const val KEY_CALL_WAITING = "haptics_call_waiting"
        private const val KEY_CALL_DISCONNECT = "haptics_call_disconnect"

        private const val KEY_FP_SUCCESS = "haptics_fp_success"
        private const val KEY_FP_ERROR = "haptics_fp_error"
        private const val KEY_BACK_GESTURE = "haptics_back_gesture"
        private const val KEY_VOLUME_SLIDER = "haptics_volume_slider"
        private const val KEY_CHARGING = "haptics_charging"
        private const val KEY_DOZE_TAP = "haptics_doze_tap"
        private const val KEY_DOZE_DOUBLE_TAP = "haptics_doze_double_tap"
        private const val KEY_DOZE_PICKUP = "haptics_doze_pickup"
        private const val KEY_INPUT_DEVICES = "haptics_input_devices"
        private const val KEY_VIBRATE_ICON = "haptics_vibrate_icon"

        private const val KEY_CAT_HARDWARE = "haptics_category_hardware"
        private const val KEY_MOTOR_MASTER = "haptics_motor_master"
        private const val KEY_WAVEFORM_DRIVE = "haptics_waveform_drive"
        private const val KEY_ACTIVE_BRAKE = "haptics_active_brake"
        private const val KEY_VBAT_COMP = "haptics_vbat_comp"
        private const val KEY_CONT_DRV_LVL = "haptics_cont_drv_lvl"
        private const val KEY_CONT_DRV_OV = "haptics_cont_drv_ov"
        private const val KEY_APPLY_ON_BOOT = "haptics_apply_on_boot"

        private const val KEY_CAT_DIAGNOSTICS = "haptics_category_diagnostics"
        private const val KEY_CALI_F0 = "haptics_cali_f0"
        private const val KEY_CALI_OSC = "haptics_cali_osc"
        private const val KEY_MEASURE_RESISTANCE = "haptics_measure_resistance"
        private const val KEY_TELEMETRY = "haptics_telemetry"
    }
}
