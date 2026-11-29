/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.resolution

import android.os.Bundle
import android.os.CountDownTimer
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
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.SwitchPreferenceCompat
import com.android.settingslib.widget.LayoutPreference
import com.android.settingslib.widget.SelectorWithWidgetPreference
import com.android.settingslib.widget.SettingsBasePreferenceFragment
import com.android.settingslib.widget.SliderPreference
import com.google.android.material.slider.LabelFormatter
import java.util.Locale
import org.lineageos.settings.R

class DisplayResolutionSettingsFragment :
    SettingsBasePreferenceFragment(),
    SelectorWithWidgetPreference.OnClickListener,
    Preference.OnPreferenceChangeListener,
    DisplayResolutionManager.RevertListener {

    private lateinit var manager: DisplayResolutionManager
    private lateinit var caps: VendorDisplayCapabilities

    private var previewBadgeText: TextView? = null
    private var previewDimensionsText: TextView? = null
    private var previewMetricsText: TextView? = null
    private var previewView: ResolutionComparisonView? = null

    private var presetsCategory: PreferenceCategory? = null
    private val presetRadios = LinkedHashMap<String, SelectorWithWidgetPreference>()

    private var customSlider: SliderPreference? = null
    private var customApplyPref: Preference? = null
    private var preserveZoomSwitch: SwitchPreferenceCompat? = null
    private var vendorInspectorPref: Preference? = null

    private var customWidthSelected: Int = 1080
    private var confirmDialog: AlertDialog? = null
    private var countdownTimer: CountDownTimer? = null
    private var updatingUi = false

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.display_resolution_settings, rootKey)
        manager = DisplayResolutionManager.getInstance(requireContext())
        caps = manager.probe()
        customWidthSelected = caps.currentBaseWidth.coerceIn(
            VendorDisplayProbe.MIN_SAFE_WIDTH,
            caps.maxSafeCustomWidth,
        )

        bindViews()
        rebuildPresetRadiosIfNeeded()
        attachListeners()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val menuHost: MenuHost = requireActivity()
        menuHost.addMenuProvider(
            object : MenuProvider {
                override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) {
                    menuInflater.inflate(R.menu.display_resolution_menu, menu)
                }

                override fun onMenuItemSelected(menuItem: MenuItem): Boolean {
                    return when (menuItem.itemId) {
                        R.id.action_resolution_reset -> {
                            manager.resetToNative()
                            Toast.makeText(
                                requireContext(),
                                R.string.display_resolution_reset_done,
                                Toast.LENGTH_SHORT,
                            ).show()
                            refreshUi()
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

    override fun onStart() {
        super.onStart()
        manager.addRevertListener(this)
    }

    override fun onStop() {
        super.onStop()
        manager.removeRevertListener(this)
        dismissCountdownUiOnly()
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
        if (manager.hasPendingConfirmation()) {
            showConfirmationDialog()
        }
    }

    override fun onPendingStateChanged() {
        if (!isAdded) return
        if (!manager.hasPendingConfirmation()) {
            dismissCountdownUiOnly()
        }
        refreshUi()
    }

    private fun bindViews() {
        val previewPref = findPreference<LayoutPreference>(KEY_PREVIEW)
        previewBadgeText = previewPref?.findViewById(R.id.resolution_preview_badge)
        previewDimensionsText = previewPref?.findViewById(R.id.resolution_preview_dimensions)
        previewMetricsText = previewPref?.findViewById(R.id.resolution_preview_metrics)
        previewView = previewPref?.findViewById(R.id.resolution_preview_graphic)

        presetsCategory = findPreference(KEY_CAT_PRESETS)
        customSlider = findPreference(KEY_CUSTOM_SLIDER)
        customApplyPref = findPreference(KEY_CUSTOM_APPLY)
        preserveZoomSwitch = findPreference(KEY_PRESERVE_ZOOM)
        vendorInspectorPref = findPreference(KEY_VENDOR_INSPECTOR)

        configureCustomSliderBounds()
    }

    private fun configureCustomSliderBounds() {
        val slider = customSlider ?: return
        val minW = VendorDisplayProbe.MIN_SAFE_WIDTH
        val maxW = caps.maxSafeCustomWidth
        if (slider.max != maxW) {
            slider.max = maxW
        }
        if (slider.min != minW) {
            if (slider.value < minW) {
                slider.value = minW
            }
            slider.min = minW
        }
        slider.sliderIncrement = VendorDisplayProbe.CUSTOM_STEP_WIDTH
        slider.updatesContinuously = true
        slider.showSliderValue = true
        slider.setLabelFormater(
            LabelFormatter { value ->
                val opt = VendorDisplayProbe.buildCustomOption(value.toInt(), caps)
                opt.labelDimensions
            },
        )
    }

    private fun rebuildPresetRadiosIfNeeded() {
        val cat = presetsCategory ?: return
        val newIds = caps.validatedOptions.map { it.id }
        if (presetRadios.keys.toList() == newIds) {
            return
        }
        cat.removeAll()
        presetRadios.clear()

        for (opt in caps.validatedOptions) {
            val pref = SelectorWithWidgetPreference(cat.context).apply {
                key = "$PREF_OPT_PREFIX${opt.id}"
                isPersistent = false
                title = formatOptionTitle(opt)
                summary = formatOptionSummary(opt)
            }
            pref.setOnClickListener(this)
            cat.addPreference(pref)
            presetRadios[opt.id] = pref
        }
    }

    private fun attachListeners() {
        customSlider?.onPreferenceChangeListener = this
        preserveZoomSwitch?.onPreferenceChangeListener = this
        customApplyPref?.setOnPreferenceClickListener {
            val targetOpt = VendorDisplayProbe.buildCustomOption(customWidthSelected, caps)
            applyWithConfirmation(targetOpt)
            true
        }
    }

    override fun onRadioButtonClicked(emiter: SelectorWithWidgetPreference) {
        val optId = emiter.key.removePrefix(PREF_OPT_PREFIX)
        val option = caps.validatedOptions.firstOrNull { it.id == optId } ?: return
        applyWithConfirmation(option)
    }

    override fun onPreferenceChange(preference: Preference, newValue: Any?): Boolean {
        if (updatingUi) return true
        return when (preference.key) {
            KEY_CUSTOM_SLIDER -> {
                val rawW = (newValue as? Int) ?: return false
                val aligned = VendorDisplayProbe.buildCustomOption(rawW, caps)
                customWidthSelected = aligned.width
                updateCustomSummary(aligned)
                true
            }
            KEY_PRESERVE_ZOOM -> {
                val enabled = (newValue as? Boolean) ?: return false
                manager.setPreserveZoomEnabled(enabled)
                true
            }
            else -> false
        }
    }

    private fun applyWithConfirmation(option: ResolutionOption) {
        val isCurrentlySame = caps.currentBaseWidth == option.width &&
            caps.currentBaseHeight == option.height &&
            (option.hardwareModeId == null || caps.currentMode?.modeId == option.hardwareModeId)
        if (isCurrentlySame) {
            refreshUi()
            return
        }

        val ok = manager.applyOption(option, requireConfirmation = true)
        if (!ok) {
            Toast.makeText(
                requireContext(),
                R.string.display_resolution_apply_failed,
                Toast.LENGTH_SHORT,
            ).show()
            refreshUi()
            return
        }

        refreshUi()
        if (manager.hasPendingConfirmation()) {
            showConfirmationDialog()
        }
    }

    private fun showConfirmationDialog() {
        dismissCountdownUiOnly()
        val remainingMs = manager.getPendingRemainingMs()
        if (remainingMs <= 0L) return

        val dialog = AlertDialog.Builder(requireContext())
            .setTitle(R.string.display_resolution_confirm_title)
            .setMessage(
                getString(
                    R.string.display_resolution_confirm_message_fmt,
                    caps.currentBaseWidth,
                    caps.currentBaseHeight,
                    ((remainingMs + 999L) / 1000L).toInt(),
                ),
            )
            .setCancelable(false)
            .setPositiveButton(R.string.display_resolution_confirm_keep) { _, _ ->
                manager.confirmPending()
            }
            .setNegativeButton(R.string.display_resolution_confirm_revert) { _, _ ->
                manager.revertPending()
            }
            .create()

        dialog.show()
        confirmDialog = dialog

        countdownTimer = object : CountDownTimer(remainingMs, 1000L) {
            override fun onTick(millisUntilFinished: Long) {
                val secs = ((millisUntilFinished + 999L) / 1000L).toInt().coerceAtLeast(1)
                confirmDialog?.setMessage(
                    getString(
                        R.string.display_resolution_confirm_message_fmt,
                        caps.currentBaseWidth,
                        caps.currentBaseHeight,
                        secs,
                    ),
                )
            }

            override fun onFinish() {
                dismissCountdownUiOnly()
            }
        }.start()
    }

    private fun dismissCountdownUiOnly() {
        countdownTimer?.cancel()
        countdownTimer = null
        confirmDialog?.dismiss()
        confirmDialog = null
    }

    private fun refreshUi() {
        updatingUi = true
        try {
            caps = manager.probe()
            rebuildPresetRadiosIfNeeded()

            val activeOpt = manager.findActiveOption(caps)
            for ((optId, pref) in presetRadios) {
                pref.isChecked = activeOpt?.id == optId
            }

            configureCustomSliderBounds()
            val sliderTarget = VendorDisplayProbe.buildCustomOption(customWidthSelected, caps)
            customSlider?.value = sliderTarget.width
            updateCustomSummary(sliderTarget)

            preserveZoomSwitch?.isChecked = manager.isPreserveZoomEnabled()

            updatePreviewCard(activeOpt)
            vendorInspectorPref?.summary = buildVendorInspectorText()
        } finally {
            updatingUi = false
        }
    }

    private fun updatePreviewCard(activeOpt: ResolutionOption?) {
        val w = caps.currentBaseWidth
        val h = caps.currentBaseHeight
        val scale = w.toFloat() / caps.nativeWidth.toFloat()
        val path = activeOpt?.compositorPath ?: when {
            w == caps.nativeWidth && h == caps.nativeHeight -> CompositorPath.PANEL_NATIVE
            maxOf(w, h) <= caps.sdeMixerLinewidth -> CompositorPath.MDP_HARDWARE
            else -> CompositorPath.GPU_SUPERSAMPLED
        }
        val ppi = VendorDisplayProbe.buildCustomOption(w, caps).computePpi(caps.diagonalInches)
        val swDp = VendorDisplayProbe.computeSwDp(w, caps.currentBaseDensity)

        previewView?.setState(scale, path)
        previewBadgeText?.text = "${VendorDisplayProbe.badgeForWidth(w)} · ${compositorShortTag(path)}"
        previewDimensionsText?.text = "$w × $h"
        previewMetricsText?.text = String.format(
            Locale.getDefault(),
            "%d DPI · ~%d PPI · sw%ddp · %.2f× · %.0f Hz",
            caps.currentBaseDensity,
            ppi,
            swDp,
            scale,
            caps.refreshRateHz,
        )
    }

    private fun updateCustomSummary(aligned: ResolutionOption) {
        val swDp = VendorDisplayProbe.computeSwDp(aligned.width, aligned.recommendedDensity)
        customSlider?.summary = getString(
            R.string.display_resolution_custom_slider_summary_fmt,
            aligned.width,
            aligned.height,
            aligned.scaleFactor,
        )
        customApplyPref?.summary = getString(
            R.string.display_resolution_custom_apply_summary_fmt,
            aligned.width,
            aligned.height,
            aligned.recommendedDensity,
            swDp,
            compositorLongDescription(aligned.compositorPath),
        )
    }

    private fun formatOptionTitle(opt: ResolutionOption): String {
        val suffix = if (opt.compositorPath == CompositorPath.PANEL_NATIVE) {
            getString(R.string.display_resolution_tag_native)
        } else {
            compositorShortTag(opt.compositorPath)
        }
        return "${opt.badge} (${opt.width} × ${opt.height}) · $suffix"
    }

    private fun formatOptionSummary(opt: ResolutionOption): String {
        val ppi = opt.computePpi(caps.diagonalInches)
        return getString(
            R.string.display_resolution_preset_summary_fmt,
            opt.scaleFactor,
            opt.recommendedDensity,
            ppi,
            compositorLongDescription(opt.compositorPath),
        )
    }

    private fun compositorShortTag(path: CompositorPath): String = when (path) {
        CompositorPath.PANEL_NATIVE -> getString(R.string.display_resolution_path_native_short)
        CompositorPath.HARDWARE_PANEL_MODE -> getString(R.string.display_resolution_path_hw_mode_short)
        CompositorPath.MDP_HARDWARE -> getString(R.string.display_resolution_path_mdp_short)
        CompositorPath.GPU_SUPERSAMPLED -> getString(R.string.display_resolution_path_gpu_short)
    }

    private fun compositorLongDescription(path: CompositorPath): String = when (path) {
        CompositorPath.PANEL_NATIVE -> getString(R.string.display_resolution_path_native_long)
        CompositorPath.HARDWARE_PANEL_MODE -> getString(R.string.display_resolution_path_hw_mode_long)
        CompositorPath.MDP_HARDWARE -> getString(R.string.display_resolution_path_mdp_long)
        CompositorPath.GPU_SUPERSAMPLED -> getString(R.string.display_resolution_path_gpu_long)
    }

    private fun buildVendorInspectorText(): String = getString(
        R.string.display_resolution_inspector_fmt,
        caps.panelName,
        caps.nativeWidth,
        caps.nativeHeight,
        caps.nativeDensity,
        caps.aspectRatioString,
        caps.supportedHardwareModes.size,
        caps.drmSysfsModes.joinToString(", "),
        caps.sdeMixerLinewidth,
        caps.maxVirtualDisplayDim,
        caps.maxGlTextureSize,
    )

    companion object {
        private const val KEY_PREVIEW = "resolution_preview"
        private const val KEY_CAT_PRESETS = "resolution_presets_cat"
        private const val KEY_CUSTOM_SLIDER = "resolution_custom_slider"
        private const val KEY_CUSTOM_APPLY = "resolution_custom_apply"
        private const val KEY_PRESERVE_ZOOM = "resolution_preserve_zoom"
        private const val KEY_VENDOR_INSPECTOR = "resolution_vendor_inspector"
        private const val PREF_OPT_PREFIX = "res_opt_"
    }
}
