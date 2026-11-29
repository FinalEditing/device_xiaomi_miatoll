/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.clearspeaker

import android.os.Bundle
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.SwitchPreferenceCompat
import com.android.settingslib.widget.LayoutPreference
import com.android.settingslib.widget.SettingsBasePreferenceFragment
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.progressindicator.CircularProgressIndicator
import java.util.Locale
import org.lineageos.settings.R

class ClearSpeakerFragment :
    SettingsBasePreferenceFragment(),
    ClearSpeakerEngine.Listener,
    Preference.OnPreferenceChangeListener {

    private lateinit var engine: ClearSpeakerEngine
    private lateinit var prefs: ClearSpeakerPrefs

    private var waveView: SpeakerWaveView? = null
    private var progressRing: CircularProgressIndicator? = null
    private var centerIcon: ImageView? = null
    private var countdownText: TextView? = null
    private var freqReadoutText: TextView? = null
    private var phaseBadgeText: TextView? = null
    private var safetyBanner: MaterialCardView? = null
    private var safetyBannerText: TextView? = null
    private var targetChipGroup: ChipGroup? = null
    private var chipBoth: Chip? = null
    private var chipBottom: Chip? = null
    private var chipEarpiece: Chip? = null
    private var actionButton: MaterialButton? = null

    private var cleanModePref: ListPreference? = null
    private var maxVolumePref: SwitchPreferenceCompat? = null
    private var vibrationAssistPref: SwitchPreferenceCompat? = null

    private var updatingChips = false

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.clear_speaker_settings, rootKey)

        val ctx = requireContext()
        engine = ClearSpeakerEngine.getInstance(ctx)
        prefs = ClearSpeakerPrefs(ctx)

        bindHeroViews()
        bindSettingsPreferences()
    }

    override fun onStart() {
        super.onStart()
        engine.addListener(this)
    }

    override fun onStop() {
        super.onStop()
        engine.removeListener(this)
    }

    override fun onDestroy() {
        super.onDestroy()
        if (activity?.isFinishing == true && activity?.isChangingConfigurations == false && engine.isRunning()) {
            engine.stop(StopReason.USER_CANCELLED)
        }
    }

    private fun bindHeroViews() {
        val heroPref = findPreference<LayoutPreference>(KEY_HERO) ?: return
        waveView = heroPref.findViewById(R.id.speaker_wave_view)
        progressRing = heroPref.findViewById(R.id.speaker_progress_ring)
        centerIcon = heroPref.findViewById(R.id.speaker_center_icon)
        countdownText = heroPref.findViewById(R.id.speaker_countdown_text)
        freqReadoutText = heroPref.findViewById(R.id.speaker_frequency_text)
        phaseBadgeText = heroPref.findViewById(R.id.speaker_phase_badge)
        safetyBanner = heroPref.findViewById(R.id.speaker_safety_banner)
        safetyBannerText = heroPref.findViewById(R.id.speaker_safety_banner_text)
        targetChipGroup = heroPref.findViewById(R.id.speaker_target_chip_group)
        chipBoth = heroPref.findViewById(R.id.chip_target_both)
        chipBottom = heroPref.findViewById(R.id.chip_target_bottom)
        chipEarpiece = heroPref.findViewById(R.id.chip_target_earpiece)
        actionButton = heroPref.findViewById(R.id.speaker_action_button)

        selectTargetChip(prefs.speakerTarget)

        targetChipGroup?.setOnCheckedStateChangeListener { _, checkedIds ->
            if (updatingChips || checkedIds.isEmpty()) return@setOnCheckedStateChangeListener
            val target = when (checkedIds.first()) {
                R.id.chip_target_bottom -> SpeakerTarget.BOTTOM
                R.id.chip_target_earpiece -> SpeakerTarget.EARPIECE
                else -> SpeakerTarget.BOTH
            }
            prefs.speakerTarget = target
            if (!engine.isRunning()) {
                renderStatus(engine.getStatus())
            }
        }

        actionButton?.setOnClickListener {
            if (engine.isRunning()) {
                engine.stop(StopReason.USER_CANCELLED)
            } else {
                val started = engine.start(
                    requestedTarget = prefs.speakerTarget,
                    mode = prefs.cleanMode,
                    maxVolumeBoost = prefs.maxVolumeBoost,
                    vibrationAssist = prefs.vibrationAssist,
                )
                if (!started) {
                    val outputs = engine.refreshOutputs()
                    val errorRes = when {
                        outputs.wiredHeadsetConnected -> R.string.clear_speaker_wired_blocked
                        !outputs.hasAnyBuiltinSpeaker -> R.string.clear_speaker_no_hardware
                        else -> null
                    }
                    errorRes?.let {
                        Toast.makeText(requireContext(), it, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun bindSettingsPreferences() {
        cleanModePref = findPreference(ClearSpeakerPrefs.KEY_MODE)
        maxVolumePref = findPreference(ClearSpeakerPrefs.KEY_MAX_VOLUME)
        vibrationAssistPref = findPreference(ClearSpeakerPrefs.KEY_VIBRATION_ASSIST)

        cleanModePref?.apply {
            value = prefs.cleanMode.key
            onPreferenceChangeListener = this@ClearSpeakerFragment
        }
        maxVolumePref?.apply {
            isChecked = prefs.maxVolumeBoost
            onPreferenceChangeListener = this@ClearSpeakerFragment
        }
        vibrationAssistPref?.apply {
            isVisible = engine.hasVibrator()
            isChecked = prefs.vibrationAssist
            onPreferenceChangeListener = this@ClearSpeakerFragment
        }
    }

    override fun onPreferenceChange(preference: Preference, newValue: Any?): Boolean {
        when (preference.key) {
            ClearSpeakerPrefs.KEY_MODE -> {
                val mode = CleanMode.fromKey(newValue as? String)
                prefs.cleanMode = mode
                return true
            }
            ClearSpeakerPrefs.KEY_MAX_VOLUME -> {
                prefs.maxVolumeBoost = (newValue as? Boolean) ?: true
                return true
            }
            ClearSpeakerPrefs.KEY_VIBRATION_ASSIST -> {
                prefs.vibrationAssist = (newValue as? Boolean) ?: true
                return true
            }
        }
        return false
    }

    override fun onClearSpeakerStatusChanged(status: CleanStatus) {
        if (!isAdded) return
        renderStatus(status)
    }

    private fun renderStatus(status: CleanStatus) {
        val outputs = status.outputs
        updateTargetChipsAvailability(outputs, status.isRunning)
        updateControlsLockState(status.isRunning)
        updateSafetyBanner(outputs)

        waveView?.updateState(
            isRunning = status.isRunning,
            isSweepStage = status.isSweepStage,
            envelope = status.envelopeLevel,
            freqHz = status.currentHz,
        )

        if (status.isRunning) {
            val progressMax = progressRing?.max ?: 1000
            progressRing?.setProgress((status.progressFraction * progressMax).toInt(), false)

            val remainingSec = status.remainingMs / 1000f
            countdownText?.text = getString(
                R.string.clear_speaker_countdown_fmt,
                String.format(Locale.US, "%.1f", remainingSec),
            )

            freqReadoutText?.text = formatFrequencyReadout(status)
            phaseBadgeText?.text = formatRunningPhaseBadge(status)

            actionButton?.text = getString(R.string.clear_speaker_stop)
            actionButton?.setIconResource(R.drawable.ic_clear_speaker_stop)
        } else {
            progressRing?.setProgress(0, false)
            countdownText?.text = getString(R.string.clear_speaker_countdown_idle)

            freqReadoutText?.text = when (status.stopReason) {
                StopReason.COMPLETED -> getString(R.string.clear_speaker_done_status)
                StopReason.FOCUS_LOST -> getString(R.string.clear_speaker_stopped_focus)
                StopReason.WIRED_CONNECTED -> getString(R.string.clear_speaker_wired_blocked)
                else -> getString(R.string.clear_speaker_ready_subtitle)
            }

            phaseBadgeText?.text = when {
                !outputs.hasAnyBuiltinSpeaker -> getString(R.string.clear_speaker_no_hardware)
                prefs.maxVolumeBoost -> getString(R.string.clear_speaker_badge_max_vol)
                else -> getString(R.string.clear_speaker_badge_ready)
            }

            actionButton?.text = getString(R.string.clear_speaker_start)
            actionButton?.setIconResource(R.drawable.ic_clear_speaker)
        }

        centerIcon?.alpha = if (status.isRunning) 1.0f else 0.85f
    }

    private fun updateTargetChipsAvailability(outputs: DeviceOutputs, isRunning: Boolean) {
        chipBoth?.isEnabled = !isRunning && outputs.hasBottomSpeaker && outputs.hasEarpiece
        chipBottom?.isEnabled = !isRunning && outputs.hasBottomSpeaker
        chipEarpiece?.isEnabled = !isRunning && outputs.hasEarpiece

        // Fallback cleanly if user selected an unavailable target (e.g. device variant without earpiece)
        var selected = prefs.speakerTarget
        if (selected == SpeakerTarget.EARPIECE && !outputs.hasEarpiece) {
            selected = if (outputs.hasBottomSpeaker) SpeakerTarget.BOTTOM else SpeakerTarget.BOTH
            prefs.speakerTarget = selected
        } else if (selected == SpeakerTarget.BOTH && (!outputs.hasBottomSpeaker || !outputs.hasEarpiece)) {
            if (outputs.hasBottomSpeaker) {
                selected = SpeakerTarget.BOTTOM
            } else if (outputs.hasEarpiece) {
                selected = SpeakerTarget.EARPIECE
            }
        }
        selectTargetChip(selected)
    }

    private fun selectTargetChip(target: SpeakerTarget) {
        updatingChips = true
        val targetId = when (target) {
            SpeakerTarget.BOTTOM -> R.id.chip_target_bottom
            SpeakerTarget.EARPIECE -> R.id.chip_target_earpiece
            SpeakerTarget.BOTH -> R.id.chip_target_both
        }
        if (targetChipGroup?.checkedChipId != targetId) {
            targetChipGroup?.check(targetId)
        }
        updatingChips = false
    }

    private fun updateControlsLockState(isRunning: Boolean) {
        cleanModePref?.isEnabled = !isRunning
        maxVolumePref?.isEnabled = !isRunning
        vibrationAssistPref?.isEnabled = !isRunning
        actionButton?.isEnabled = isRunning || (!engine.getStatus().outputs.wiredHeadsetConnected &&
            engine.getStatus().outputs.hasAnyBuiltinSpeaker)
    }

    private fun updateSafetyBanner(outputs: DeviceOutputs) {
        val ctx = context ?: return
        when {
            outputs.wiredHeadsetConnected -> {
                safetyBanner?.visibility = View.VISIBLE
                safetyBanner?.setCardBackgroundColor(
                    ctx.getColor(R.color.settingslib_materialColorErrorContainer),
                )
                safetyBannerText?.setTextColor(
                    ctx.getColor(R.color.settingslib_materialColorOnErrorContainer),
                )
                safetyBannerText?.setText(R.string.clear_speaker_wired_blocked)
            }
            outputs.bluetoothConnected -> {
                safetyBanner?.visibility = View.VISIBLE
                safetyBanner?.setCardBackgroundColor(
                    ctx.getColor(R.color.settingslib_materialColorSecondaryContainer),
                )
                safetyBannerText?.setTextColor(
                    ctx.getColor(R.color.settingslib_materialColorOnSecondaryContainer),
                )
                safetyBannerText?.setText(R.string.clear_speaker_bt_bypass_note)
            }
            else -> {
                safetyBanner?.visibility = View.GONE
            }
        }
    }

    private fun formatFrequencyReadout(status: CleanStatus): String {
        val hz = status.currentHz
        val freqStr = if (hz >= 1000f) {
            String.format(Locale.US, "%.1f kHz", hz / 1000f)
        } else {
            String.format(Locale.US, "%d Hz", hz.toInt())
        }
        val stageStr = if (status.isSweepStage) {
            getString(R.string.clear_speaker_stage_sweep)
        } else {
            getString(R.string.clear_speaker_stage_pulse)
        }
        return "$freqStr • $stageStr"
    }

    private fun formatRunningPhaseBadge(status: CleanStatus): String {
        val speakerName = when (status.activeTarget) {
            SpeakerTarget.EARPIECE -> getString(R.string.clear_speaker_target_earpiece)
            else -> getString(R.string.clear_speaker_target_bottom)
        }
        return if (status.totalPhases > 1) {
            getString(
                R.string.clear_speaker_phase_fmt,
                speakerName,
                status.activePhaseIndex + 1,
                status.totalPhases,
            )
        } else {
            speakerName
        }
    }

    companion object {
        private const val KEY_HERO = "clear_speaker_hero"
    }
}
