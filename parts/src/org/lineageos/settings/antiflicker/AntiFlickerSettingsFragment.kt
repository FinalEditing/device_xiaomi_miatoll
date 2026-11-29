/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.antiflicker

import android.database.ContentObserver
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.TextView
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import com.android.settingslib.widget.LayoutPreference
import com.android.settingslib.widget.SelectorWithWidgetPreference
import com.android.settingslib.widget.SettingsBasePreferenceFragment
import com.android.settingslib.widget.SliderPreference
import com.google.android.material.slider.LabelFormatter
import org.lineageos.settings.R

class AntiFlickerSettingsFragment :
    SettingsBasePreferenceFragment(),
    SelectorWithWidgetPreference.OnClickListener,
    Preference.OnPreferenceChangeListener {

    private lateinit var manager: AntiFlickerManager

    private var previewBadgeText: TextView? = null
    private var previewCaptionText: TextView? = null
    private var waveformView: AntiFlickerWaveformView? = null

    private var regularRadio: SelectorWithWidgetPreference? = null
    private var lowLightRadio: SelectorWithWidgetPreference? = null
    private var calibrationCategory: PreferenceCategory? = null
    private var thresholdSlider: SliderPreference? = null
    private var telemetryPref: Preference? = null

    private val handler = Handler(Looper.getMainLooper())
    private val brightnessObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean, uri: Uri?) {
            refreshUi()
        }
    }

    private val pctLabelFormatter = LabelFormatter { value -> "${value.toInt()}%" }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.anti_flicker_settings, rootKey)
        manager = AntiFlickerManager.getInstance(requireContext())

        bindViews()
        attachListeners()
    }

    override fun onResume() {
        super.onResume()
        requireContext().contentResolver.registerContentObserver(
            Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS),
            false,
            brightnessObserver,
        )
        refreshUi()
    }

    override fun onPause() {
        super.onPause()
        requireContext().contentResolver.unregisterContentObserver(brightnessObserver)
    }

    private fun bindViews() {
        val previewPref = findPreference<LayoutPreference>(KEY_PREVIEW)
        previewBadgeText = previewPref?.findViewById(R.id.anti_flicker_mode_badge)
        previewCaptionText = previewPref?.findViewById(R.id.anti_flicker_preview_caption)
        waveformView = previewPref?.findViewById(R.id.anti_flicker_waveform)

        regularRadio = findPreference(KEY_MODE_REGULAR)
        lowLightRadio = findPreference(KEY_MODE_LOW_LIGHT)
        calibrationCategory = findPreference(KEY_CAT_CALIBRATION)
        thresholdSlider = findPreference(KEY_THRESHOLD)
        telemetryPref = findPreference(KEY_TELEMETRY)

        thresholdSlider?.apply {
            sliderIncrement = 1
            updatesContinuously = true
            showSliderValue = true
            setLabelFormater(pctLabelFormatter)
        }
    }

    private fun attachListeners() {
        regularRadio?.setOnClickListener(this)
        lowLightRadio?.setOnClickListener(this)
        thresholdSlider?.onPreferenceChangeListener = this
    }

    override fun onRadioButtonClicked(emiter: SelectorWithWidgetPreference) {
        val newMode = when (emiter.key) {
            KEY_MODE_LOW_LIGHT -> AntiFlickerMode.LOW_LIGHT
            else -> AntiFlickerMode.REGULAR
        }
        if (manager.getMode() != newMode) {
            manager.setMode(newMode)
        }
        refreshUi()
    }

    override fun onPreferenceChange(preference: Preference, newValue: Any?): Boolean {
        if (preference.key == KEY_THRESHOLD) {
            val pct = (newValue as? Int) ?: return false
            manager.setThresholdPct(pct)
            refreshUi()
            return true
        }
        return false
    }

    private fun refreshUi() {
        val telemetry = manager.getTelemetry()
        val isLowLight = telemetry.mode == AntiFlickerMode.LOW_LIGHT

        regularRadio?.isChecked = !isLowLight
        lowLightRadio?.isChecked = isLowLight

        thresholdSlider?.isVisible = isLowLight
        thresholdSlider?.value = telemetry.thresholdPct
        thresholdSlider?.summary = getString(
            R.string.anti_flicker_threshold_summary_fmt,
            telemetry.thresholdPct,
            telemetry.hwThresholdLevel,
            telemetry.maxBlLevel,
        )

        waveformView?.setState(telemetry.mode, telemetry.thresholdPct)

        previewBadgeText?.text = if (isLowLight) {
            if (telemetry.activeNow) {
                getString(R.string.anti_flicker_badge_active)
            } else {
                getString(R.string.anti_flicker_badge_standby_fmt, telemetry.thresholdPct)
            }
        } else {
            getString(R.string.anti_flicker_badge_regular)
        }

        previewCaptionText?.text = if (isLowLight) {
            getString(R.string.anti_flicker_preview_caption_low_light, telemetry.panelName)
        } else {
            getString(R.string.anti_flicker_preview_caption_regular, telemetry.panelName)
        }

        telemetryPref?.summary = buildTelemetrySummary(telemetry)
    }

    private fun buildTelemetrySummary(t: AntiFlickerTelemetry): String {
        val backendLabel = when (t.backend) {
            AntiFlickerBackend.HARDWARE_WLED_PCC -> getString(R.string.anti_flicker_backend_wled_pcc)
            AntiFlickerBackend.KERNEL_DC_NODE -> getString(R.string.anti_flicker_backend_kernel_dc)
            AntiFlickerBackend.SOFTWARE_EXTRA_DIM -> getString(R.string.anti_flicker_backend_sw_fallback)
        }
        val cabcLabel = if (t.cabcLockedOff) {
            getString(R.string.anti_flicker_cabc_locked_off)
        } else {
            getString(R.string.anti_flicker_cabc_dynamic)
        }
        val blLine = if (t.requestedBlLevel != null && t.hwBlLevel != null) {
            getString(
                R.string.anti_flicker_bl_metrics_fmt,
                t.requestedBlLevel,
                t.hwBlLevel,
                t.maxBlLevel,
                t.pccScalePct,
            )
        } else {
            getString(
                R.string.anti_flicker_bl_basic_fmt,
                t.hwBlLevel ?: 0,
                t.maxBlLevel,
            )
        }
        return "$backendLabel\n${t.panelName} • $cabcLabel\n$blLine"
    }

    companion object {
        private const val KEY_PREVIEW = "anti_flicker_preview"
        private const val KEY_MODE_REGULAR = "anti_flicker_regular"
        private const val KEY_MODE_LOW_LIGHT = "anti_flicker_low_light"
        private const val KEY_CAT_CALIBRATION = "anti_flicker_cat_calibration"
        private const val KEY_THRESHOLD = "anti_flicker_threshold"
        private const val KEY_TELEMETRY = "anti_flicker_telemetry"
    }
}
