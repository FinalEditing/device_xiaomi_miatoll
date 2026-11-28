/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.kcal

import android.content.ComponentName
import android.os.Bundle
import android.service.quicksettings.TileService
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.view.MenuHost
import androidx.core.view.MenuProvider
import androidx.lifecycle.Lifecycle
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.SwitchPreferenceCompat
import com.android.settingslib.widget.MainSwitchPreference
import com.android.settingslib.widget.SettingsBasePreferenceFragment
import com.android.settingslib.widget.SliderPreference
import com.google.android.material.slider.LabelFormatter
import org.lineageos.settings.R

class KcalSettingsFragment :
    SettingsBasePreferenceFragment(),
    Preference.OnPreferenceChangeListener {

    private lateinit var manager: KcalManager
    private lateinit var caps: KcalCapabilities
    private var config: KcalConfig = KcalConfig()
    private var updatingUi = false

    private var masterSwitch: MainSwitchPreference? = null
    private var presetPref: ListPreference? = null
    private var redSlider: SliderPreference? = null
    private var greenSlider: SliderPreference? = null
    private var blueSlider: SliderPreference? = null
    private var minSlider: SliderPreference? = null
    private var satSlider: SliderPreference? = null
    private var valSlider: SliderPreference? = null
    private var contSlider: SliderPreference? = null
    private var hueSlider: SliderPreference? = null
    private var grayscaleSwitch: SwitchPreferenceCompat? = null
    private var invertSwitch: SwitchPreferenceCompat? = null
    private var setOnBootSwitch: SwitchPreferenceCompat? = null

    private var presetsCategory: PreferenceCategory? = null
    private var rgbCategory: PreferenceCategory? = null
    private var pictureCategory: PreferenceCategory? = null
    private var modesCategory: PreferenceCategory? = null

    private val intLabelFormatter = LabelFormatter { value -> value.toInt().toString() }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.kcal_settings, rootKey)

        manager = KcalManager.getInstance(requireContext())
        caps = manager.capabilities
        if (!caps.isSupported) {
            activity?.finish()
            return
        }

        bindPreferences()
        configureDynamicVisibility()
        attachListeners()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val menuHost: MenuHost = requireActivity()
        menuHost.addMenuProvider(
            object : MenuProvider {
                override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) {
                    menuInflater.inflate(R.menu.kcal_menu, menu)
                }

                override fun onMenuItemSelected(menuItem: MenuItem): Boolean {
                    return when (menuItem.itemId) {
                        R.id.action_kcal_reset -> {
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
        if (!caps.isSupported) {
            activity?.finish()
            return
        }
        config = manager.syncFromKernel()
        refreshUi()
    }

    private fun bindPreferences() {
        masterSwitch = findPreference(KEY_ENABLE)
        presetPref = findPreference(KEY_PRESET)
        redSlider = findPreference(KEY_RED)
        greenSlider = findPreference(KEY_GREEN)
        blueSlider = findPreference(KEY_BLUE)
        minSlider = findPreference(KEY_MIN)
        satSlider = findPreference(KEY_SAT)
        valSlider = findPreference(KEY_VAL)
        contSlider = findPreference(KEY_CONT)
        hueSlider = findPreference(KEY_HUE)
        grayscaleSwitch = findPreference(KEY_GRAYSCALE)
        invertSwitch = findPreference(KEY_INVERT)
        setOnBootSwitch = findPreference(KEY_SET_ON_BOOT)

        presetsCategory = findPreference(KEY_CAT_PRESETS)
        rgbCategory = findPreference(KEY_CAT_RGB)
        pictureCategory = findPreference(KEY_CAT_PICTURE)
        modesCategory = findPreference(KEY_CAT_MODES)

        listOfNotNull(
            redSlider,
            greenSlider,
            blueSlider,
            minSlider,
            satSlider,
            valSlider,
            contSlider,
            hueSlider,
        ).forEach { slider ->
            slider.sliderIncrement = 1
            slider.updatesContinuously = true
            slider.showSliderValue = true
            slider.setLabelFormater(intLabelFormatter)
        }
    }

    private fun configureDynamicVisibility() {
        redSlider?.isVisible = caps.hasRgb
        greenSlider?.isVisible = caps.hasRgb
        blueSlider?.isVisible = caps.hasRgb
        minSlider?.isVisible = caps.hasMin
        rgbCategory?.isVisible = caps.hasRgb || caps.hasMin

        satSlider?.isVisible = caps.hasSat
        valSlider?.isVisible = caps.hasVal
        contSlider?.isVisible = caps.hasCont
        hueSlider?.isVisible = caps.hasHue
        pictureCategory?.isVisible = caps.hasAnyPictureAdjustment

        grayscaleSwitch?.isVisible = caps.hasSat
        invertSwitch?.isVisible = caps.hasInvert
        setOnBootSwitch?.isVisible = true
        modesCategory?.isVisible = true
    }

    private fun attachListeners() {
        masterSwitch?.onPreferenceChangeListener = this
        presetPref?.onPreferenceChangeListener = this
        redSlider?.onPreferenceChangeListener = this
        greenSlider?.onPreferenceChangeListener = this
        blueSlider?.onPreferenceChangeListener = this
        minSlider?.onPreferenceChangeListener = this
        satSlider?.onPreferenceChangeListener = this
        valSlider?.onPreferenceChangeListener = this
        contSlider?.onPreferenceChangeListener = this
        hueSlider?.onPreferenceChangeListener = this
        grayscaleSwitch?.onPreferenceChangeListener = this
        invertSwitch?.onPreferenceChangeListener = this
        setOnBootSwitch?.onPreferenceChangeListener = this
    }

    override fun onPreferenceChange(preference: Preference, newValue: Any?): Boolean {
        if (updatingUi) {
            return true
        }

        when (preference.key) {
            KEY_ENABLE -> {
                val enabled = newValue as? Boolean ?: return false
                config = manager.applyAndSave(config.copy(enabled = enabled))
                refreshUi()
                requestTileUpdate()
                return true
            }

            KEY_PRESET -> {
                val presetKey = newValue as? String ?: return false
                val preset = KcalPreset.fromKey(presetKey)
                if (preset != null) {
                    config = manager.applyPreset(preset)
                    refreshUi()
                    requestTileUpdate()
                }
                return true
            }

            KEY_RED -> {
                val v = newValue as? Int ?: return false
                config = manager.applyAndSave(config.copy(red = v))
                updateSummariesAndPreset()
                return true
            }

            KEY_GREEN -> {
                val v = newValue as? Int ?: return false
                config = manager.applyAndSave(config.copy(green = v))
                updateSummariesAndPreset()
                return true
            }

            KEY_BLUE -> {
                val v = newValue as? Int ?: return false
                config = manager.applyAndSave(config.copy(blue = v))
                updateSummariesAndPreset()
                return true
            }

            KEY_MIN -> {
                val newMin = (newValue as? Int ?: return false)
                    .coerceIn(KcalNode.RGB_MIN_HARD, KcalNode.RGB_MIN_UI_MAX)
                val clampedConfig = config.copy(
                    minRgb = newMin,
                    red = maxOf(config.red, newMin),
                    green = maxOf(config.green, newMin),
                    blue = maxOf(config.blue, newMin),
                )
                config = manager.applyAndSave(clampedConfig)
                refreshUi()
                return true
            }

            KEY_SAT -> {
                val v = newValue as? Int ?: return false
                val isGray = v == KcalNode.SAT_GRAYSCALE
                val updated = if (isGray) {
                    config.copy(grayscale = true)
                } else {
                    config.copy(saturation = v, grayscale = false)
                }
                config = manager.applyAndSave(updated)
                if (isGray) {
                    refreshUi()
                } else {
                    updateSummariesAndPreset()
                }
                return true
            }

            KEY_VAL -> {
                val v = newValue as? Int ?: return false
                config = manager.applyAndSave(config.copy(value = v))
                updateSummariesAndPreset()
                return true
            }

            KEY_CONT -> {
                val v = newValue as? Int ?: return false
                config = manager.applyAndSave(config.copy(contrast = v))
                updateSummariesAndPreset()
                return true
            }

            KEY_HUE -> {
                val v = newValue as? Int ?: return false
                config = manager.applyAndSave(config.copy(hue = v))
                updateSummariesAndPreset()
                return true
            }

            KEY_GRAYSCALE -> {
                val enabled = newValue as? Boolean ?: return false
                val restoredSat = if (!enabled && config.saturation <= KcalNode.SAT_GRAYSCALE) {
                    KcalNode.SAT_DEFAULT
                } else {
                    config.saturation
                }
                config = manager.applyAndSave(
                    config.copy(grayscale = enabled, saturation = restoredSat),
                )
                refreshUi()
                return true
            }

            KEY_INVERT -> {
                val enabled = newValue as? Boolean ?: return false
                config = manager.applyAndSave(config.copy(invert = enabled))
                updateSummariesAndPreset()
                return true
            }

            KEY_SET_ON_BOOT -> {
                val enabled = newValue as? Boolean ?: return false
                config = config.copy(setOnBoot = enabled)
                manager.saveConfig(config)
                return true
            }
        }
        return false
    }

    private fun refreshUi() {
        updatingUi = true
        try {
            val active = config.enabled
            masterSwitch?.isChecked = active

            // Update safe RGB slider minimums before setting values so Material Slider
            // never sees value < valueFrom or valueFrom >= valueTo.
            val safeMin = config.minRgb.coerceIn(KcalNode.RGB_MIN_HARD, KcalNode.RGB_MIN_UI_MAX)
            updateSliderSafe(redSlider, safeMin, KcalNode.RGB_MAX, config.red)
            updateSliderSafe(greenSlider, safeMin, KcalNode.RGB_MAX, config.green)
            updateSliderSafe(blueSlider, safeMin, KcalNode.RGB_MAX, config.blue)
            updateSliderSafe(minSlider, KcalNode.RGB_MIN_HARD, KcalNode.RGB_MIN_UI_MAX, safeMin)

            val displayedSat = if (config.grayscale) KcalNode.SAT_GRAYSCALE else config.saturation
            updateSliderSafe(satSlider, KcalNode.SAT_MIN, KcalNode.SAT_MAX, displayedSat)
            updateSliderSafe(valSlider, KcalNode.VAL_MIN, KcalNode.VAL_MAX, config.value)
            updateSliderSafe(contSlider, KcalNode.CONT_MIN, KcalNode.CONT_MAX, config.contrast)
            updateSliderSafe(hueSlider, KcalNode.HUE_MIN, KcalNode.HUE_MAX, config.hue)

            grayscaleSwitch?.isChecked = config.grayscale
            invertSwitch?.isChecked = config.invert
            setOnBootSwitch?.isChecked = config.setOnBoot

            // Enable/disable controls according to master toggle and grayscale state
            presetPref?.isEnabled = active
            redSlider?.isEnabled = active
            greenSlider?.isEnabled = active
            blueSlider?.isEnabled = active
            minSlider?.isEnabled = active
            satSlider?.isEnabled = active && !config.grayscale
            valSlider?.isEnabled = active
            contSlider?.isEnabled = active
            hueSlider?.isEnabled = active
            grayscaleSwitch?.isEnabled = active
            invertSwitch?.isEnabled = active
            // Keep "Apply on boot" always configurable so users can persist OFF state too
            setOnBootSwitch?.isEnabled = true

            updateSummariesAndPresetInternal()
        } finally {
            updatingUi = false
        }
    }

    private fun updateSliderSafe(slider: SliderPreference?, min: Int, max: Int, value: Int) {
        if (slider == null) return
        val clampedValue = value.coerceIn(min, max)
        if (slider.max != max) {
            slider.max = max
        }
        if (slider.min != min) {
            // Ensure current value is within new bounds before/after updating min
            if (slider.value < min) {
                slider.value = clampedValue
            }
            slider.min = min
        }
        slider.value = clampedValue
    }

    private fun updateSummariesAndPreset() {
        updatingUi = true
        try {
            updateSummariesAndPresetInternal()
        } finally {
            updatingUi = false
        }
    }

    private fun updateSummariesAndPresetInternal() {
        redSlider?.summary = formatValue(config.red, KcalNode.RGB_DEFAULT)
        greenSlider?.summary = formatValue(config.green, KcalNode.RGB_DEFAULT)
        blueSlider?.summary = formatValue(config.blue, KcalNode.RGB_DEFAULT)
        minSlider?.summary = getString(R.string.kcal_min_summary, config.minRgb)

        satSlider?.summary = if (config.grayscale) {
            getString(R.string.kcal_sat_grayscale_summary)
        } else {
            formatValue(config.saturation, KcalNode.SAT_DEFAULT)
        }
        valSlider?.summary = formatValue(config.value, KcalNode.VAL_DEFAULT)
        contSlider?.summary = formatValue(config.contrast, KcalNode.CONT_DEFAULT)
        hueSlider?.summary = formatValue(config.hue, KcalNode.HUE_DEFAULT)

        val matchedKey = KcalPreset.findMatchingKey(config, caps)
        presetPref?.value = matchedKey
    }

    private fun formatValue(current: Int, defaultVal: Int): String {
        return if (current == defaultVal) {
            getString(R.string.kcal_value_default_fmt, current)
        } else {
            getString(R.string.kcal_value_fmt, current)
        }
    }

    private fun showResetConfirmDialog() {
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.kcal_reset_title)
            .setMessage(R.string.kcal_reset_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.kcal_reset_confirm) { _, _ ->
                config = manager.resetToDefaults()
                refreshUi()
                requestTileUpdate()
                Toast.makeText(requireContext(), R.string.kcal_reset_done, Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun requestTileUpdate() {
        val ctx = context ?: return
        TileService.requestListeningState(
            ctx,
            ComponentName(ctx, KcalTileService::class.java),
        )
    }

    companion object {
        private const val KEY_ENABLE = "kcal_enable"
        private const val KEY_PRESET = "kcal_preset"
        private const val KEY_RED = "kcal_red"
        private const val KEY_GREEN = "kcal_green"
        private const val KEY_BLUE = "kcal_blue"
        private const val KEY_MIN = "kcal_min"
        private const val KEY_SAT = "kcal_sat"
        private const val KEY_VAL = "kcal_val"
        private const val KEY_CONT = "kcal_cont"
        private const val KEY_HUE = "kcal_hue"
        private const val KEY_GRAYSCALE = "kcal_grayscale"
        private const val KEY_INVERT = "kcal_invert"
        private const val KEY_SET_ON_BOOT = "kcal_set_on_boot"

        private const val KEY_CAT_PRESETS = "kcal_category_presets"
        private const val KEY_CAT_RGB = "kcal_category_rgb"
        private const val KEY_CAT_PICTURE = "kcal_category_picture"
        private const val KEY_CAT_MODES = "kcal_category_modes"
    }
}
