/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.batterycare

import android.content.ComponentName
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.TileService
import android.text.format.DateUtils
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
import com.android.settingslib.widget.SettingsBasePreferenceFragment
import com.google.android.material.chip.Chip
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import org.lineageos.settings.R

class BatteryCareFragment :
    SettingsBasePreferenceFragment(),
    Preference.OnPreferenceChangeListener,
    Preference.OnPreferenceClickListener {

    private lateinit var manager: BatteryCareManager
    private lateinit var caps: BatteryHardwareCapabilities

    private val mainHandler = Handler(Looper.getMainLooper())
    private val pollExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "XiaomiParts-BattCarePoll").apply { isDaemon = true }
    }

    private var pollingActive = false
    private var activeOperationText: String? = null
    private var activeProgressFraction: Float? = null
    private var latestSnapshot: BatteryLiveSnapshot? = null

    // Hero views
    private var heroBadgeText: TextView? = null
    private var heroSubtitleText: TextView? = null
    private var diagnosticView: BatteryDiagnosticView? = null
    private var metricPowerValue: TextView? = null
    private var metricVoltageValue: TextView? = null
    private var metricHealthValue: TextView? = null
    private var chipHealthCheck: Chip? = null
    private var chipChargerTest: Chip? = null
    private var chipFgReset: Chip? = null
    private var chipRenegotiate: Chip? = null

    // Preferences
    private var fakeChargeGuardSwitch: SwitchPreferenceCompat? = null
    private var chargerBenchmarkPref: Preference? = null
    private var liveChargerStatusPref: Preference? = null

    private var chargingRecalCategory: PreferenceCategory? = null
    private var renegotiatePref: Preference? = null
    private var softResetPathPref: Preference? = null

    private var socDriftPref: Preference? = null
    private var fgResetPref: Preference? = null
    private var guidedCalPref: Preference? = null
    private var resetStatsPref: Preference? = null
    private var resetLearnedCapPref: Preference? = null

    private var healthAuditPref: Preference? = null
    private var healthDetailsPref: Preference? = null

    private val livePollRunnable = object : Runnable {
        override fun run() {
            if (!pollingActive || !isAdded) return
            pollExecutor.execute {
                val snap = manager.captureSnapshot()
                mainHandler.post {
                    if (!pollingActive || !isAdded) return@post
                    latestSnapshot = snap
                    renderSnapshot(snap)
                    mainHandler.postDelayed(this, LIVE_POLL_INTERVAL_MS)
                }
            }
        }
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.battery_care_settings, rootKey)
        manager = BatteryCareManager.getInstance(requireContext())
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
                    menuInflater.inflate(R.menu.battery_care_menu, menu)
                }

                override fun onMenuItemSelected(menuItem: MenuItem): Boolean {
                    return when (menuItem.itemId) {
                        R.id.action_battery_care_clear_history -> {
                            showClearHistoryDialog()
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
        caps = BatteryCareNode.probe(force = false)
        configureHardwareVisibility()
        fakeChargeGuardSwitch?.isChecked = manager.loadConfig().fakeChargeGuardEnabled
        startLivePolling()
    }

    override fun onPause() {
        stopLivePolling()
        super.onPause()
    }

    override fun onDestroy() {
        stopLivePolling()
        pollExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun bindHeroViews() {
        val heroPref = findPreference<LayoutPreference>(KEY_HERO) ?: return
        heroBadgeText = heroPref.findViewById(R.id.battery_care_hero_badge)
        heroSubtitleText = heroPref.findViewById(R.id.battery_care_hero_subtitle)
        diagnosticView = heroPref.findViewById(R.id.battery_care_diagnostic_view)
        metricPowerValue = heroPref.findViewById(R.id.battery_care_metric_power_value)
        metricVoltageValue = heroPref.findViewById(R.id.battery_care_metric_voltage_value)
        metricHealthValue = heroPref.findViewById(R.id.battery_care_metric_health_value)

        chipHealthCheck = heroPref.findViewById<Chip>(R.id.chip_quick_health_check)?.apply {
            setOnClickListener { startHealthAudit() }
        }
        chipChargerTest = heroPref.findViewById<Chip>(R.id.chip_quick_charger_test)?.apply {
            setOnClickListener { startChargerBenchmark() }
        }
        chipFgReset = heroPref.findViewById<Chip>(R.id.chip_quick_fg_reset)?.apply {
            setOnClickListener { confirmFuelGaugeReset() }
        }
        chipRenegotiate = heroPref.findViewById<Chip>(R.id.chip_quick_renegotiate)?.apply {
            setOnClickListener { startRenegotiateCharger() }
        }
    }

    private fun bindPreferences() {
        fakeChargeGuardSwitch = findPreference(KEY_FAKE_CHARGE_GUARD)
        chargerBenchmarkPref = findPreference(KEY_CHARGER_BENCHMARK)
        liveChargerStatusPref = findPreference(KEY_LIVE_CHARGER_STATUS)

        chargingRecalCategory = findPreference(KEY_CAT_CHARGING_RECAL)
        renegotiatePref = findPreference(KEY_RENEGOTIATE)
        softResetPathPref = findPreference(KEY_SOFT_RESET_PATH)

        socDriftPref = findPreference(KEY_SOC_DRIFT)
        fgResetPref = findPreference(KEY_FG_RESET)
        guidedCalPref = findPreference(KEY_GUIDED_CAL)
        resetStatsPref = findPreference(KEY_RESET_STATS)
        resetLearnedCapPref = findPreference(KEY_RESET_LEARNED_CAP)

        healthAuditPref = findPreference(KEY_HEALTH_AUDIT)
        healthDetailsPref = findPreference(KEY_HEALTH_DETAILS)
    }

    private fun configureHardwareVisibility() {
        renegotiatePref?.isVisible = caps.canRenegotiateCharger
        softResetPathPref?.isVisible = caps.canSoftResetPath
        chargingRecalCategory?.isVisible = caps.canRenegotiateCharger || caps.canSoftResetPath

        fgResetPref?.isVisible = caps.hasFgReset
        resetLearnedCapPref?.isVisible = caps.hasChargeFullWrite

        chipFgReset?.visibility = if (caps.hasFgReset) View.VISIBLE else View.GONE
        chipRenegotiate?.visibility = if (caps.canRenegotiateCharger) View.VISIBLE else View.GONE
    }

    private fun attachListeners() {
        fakeChargeGuardSwitch?.onPreferenceChangeListener = this
        chargerBenchmarkPref?.onPreferenceClickListener = this
        renegotiatePref?.onPreferenceClickListener = this
        softResetPathPref?.onPreferenceClickListener = this
        fgResetPref?.onPreferenceClickListener = this
        guidedCalPref?.onPreferenceClickListener = this
        resetStatsPref?.onPreferenceClickListener = this
        resetLearnedCapPref?.onPreferenceClickListener = this
        healthAuditPref?.onPreferenceClickListener = this
    }

    private fun startLivePolling() {
        if (pollingActive) return
        pollingActive = true
        mainHandler.removeCallbacks(livePollRunnable)
        mainHandler.post(livePollRunnable)
    }

    private fun stopLivePolling() {
        pollingActive = false
        mainHandler.removeCallbacks(livePollRunnable)
    }

    override fun onPreferenceChange(preference: Preference, newValue: Any?): Boolean {
        if (preference.key == KEY_FAKE_CHARGE_GUARD && newValue is Boolean) {
            manager.setFakeChargeGuardEnabled(newValue)
            requestTileRefresh()
            return true
        }
        return false
    }

    override fun onPreferenceClick(preference: Preference): Boolean {
        if (manager.isBusy()) {
            Toast.makeText(
                requireContext(),
                R.string.battery_care_busy_toast,
                Toast.LENGTH_SHORT,
            ).show()
            return true
        }
        when (preference.key) {
            KEY_CHARGER_BENCHMARK -> startChargerBenchmark()
            KEY_RENEGOTIATE -> startRenegotiateCharger()
            KEY_SOFT_RESET_PATH -> confirmSoftResetPath()
            KEY_FG_RESET -> confirmFuelGaugeReset()
            KEY_GUIDED_CAL -> showGuidedCalibrationDialog()
            KEY_RESET_STATS -> confirmResetBatteryStats()
            KEY_RESET_LEARNED_CAP -> confirmResetLearnedCapacity()
            KEY_HEALTH_AUDIT -> startHealthAudit()
            else -> return false
        }
        return true
    }

    // ---- Live UI Rendering ----

    private fun renderSnapshot(snap: BatteryLiveSnapshot) {
        if (!isAdded) return
        val ctx = requireContext()
        val isBusy = manager.isBusy()
        updateInteractiveEnabled(!isBusy)

        // 1. Hero status badge, visualizer ring & waveform, subtitle
        val lastHealth = manager.loadLastHealthReport()
        val activeAlert = manager.activeFakeChargeAlert
        val visualStatus: BatteryDiagnosticView.VisualStatus
        val badgeText: String
        val ringFraction: Float
        val ringText: String
        val ringSub: String

        if (activeOperationText != null) {
            visualStatus = BatteryDiagnosticView.VisualStatus.ACTIVE_TEST
            badgeText = activeOperationText!!
            val pct = ((activeProgressFraction ?: 0.5f) * 100f).toInt().coerceIn(0, 100)
            ringFraction = activeProgressFraction ?: 0.5f
            ringText = "$pct%"
            ringSub = getString(R.string.battery_care_ring_scanning)
        } else if (activeAlert?.isFakeOrFaulty == true) {
            visualStatus = BatteryDiagnosticView.VisualStatus.DANGER
            badgeText = getString(R.string.battery_care_badge_fake_charge)
            ringFraction = (activeAlert.stabilityScore / 100f).coerceIn(0.1f, 1f)
            ringText = "${snap.currentNowMa ?: 0} mA"
            ringSub = getString(R.string.battery_care_ring_alert)
        } else if (snap.hasSignificantSocDrift) {
            visualStatus = BatteryDiagnosticView.VisualStatus.WARNING
            badgeText = getString(R.string.battery_care_badge_drift)
            ringFraction = (snap.uiCapacityPct / 100f).coerceIn(0f, 1f)
            ringText = "${snap.uiCapacityPct}%"
            ringSub = getString(R.string.battery_care_ring_drift)
        } else if (snap.isPlugged) {
            val w = snap.batteryPowerWatts ?: 0f
            val isNegative = (snap.currentNowMa ?: 0) < -50 && !snap.isBypassActive && !snap.isInputSuspended
            visualStatus = when {
                isNegative -> BatteryDiagnosticView.VisualStatus.DANGER
                snap.isBypassActive -> BatteryDiagnosticView.VisualStatus.WARNING
                else -> BatteryDiagnosticView.VisualStatus.HEALTHY
            }
            badgeText = when {
                snap.isBypassActive -> getString(R.string.battery_care_badge_bypass)
                isNegative -> getString(R.string.battery_care_badge_draining_plugged)
                else -> getString(
                    R.string.battery_care_badge_charging_fmt,
                    snap.chargerProtocol ?: "USB",
                )
            }
            ringFraction = (snap.uiCapacityPct / 100f).coerceIn(0f, 1f)
            ringText = String.format(Locale.US, "%.1fW", abs(w))
            ringSub = "${snap.uiCapacityPct}%"
        } else {
            val healthPct = lastHealth?.score ?: snap.sohPct.takeIf { it in 1..100 } ?: snap.uiCapacityPct
            visualStatus = when {
                healthPct in 1..69 -> BatteryDiagnosticView.VisualStatus.DANGER
                healthPct in 70..79 -> BatteryDiagnosticView.VisualStatus.WARNING
                else -> BatteryDiagnosticView.VisualStatus.HEALTHY
            }
            badgeText = if (lastHealth != null) {
                getString(
                    R.string.battery_care_badge_health_fmt,
                    BatteryCareSummaryProvider.gradeLabel(ctx, lastHealth.grade),
                    lastHealth.score,
                )
            } else if (snap.sohPct in 1..100) {
                getString(R.string.battery_care_badge_soh_fmt, snap.sohPct)
            } else {
                getString(R.string.battery_care_badge_ready)
            }
            ringFraction = (healthPct / 100f).coerceIn(0f, 1f)
            ringText = if (healthPct >= 0) "$healthPct%" else "--%"
            ringSub = getString(
                if (lastHealth != null || snap.sohPct in 1..100) {
                    R.string.battery_care_ring_health
                } else {
                    R.string.battery_care_ring_level
                },
            )
        }

        heroBadgeText?.text = badgeText
        diagnosticView?.updateLiveSample(
            ringProgress = ringFraction,
            ringText = ringText,
            ringSubLabel = ringSub,
            currentMa = snap.currentNowMa,
            visualStatus = visualStatus,
        )

        heroSubtitleText?.text = when {
            activeOperationText != null -> activeOperationText
            activeAlert?.isFakeOrFaulty == true -> FakeChargeGuardMonitor.formatPrimaryFakeReason(ctx, activeAlert)
            snap.isPlugged -> {
                val vbus = if (snap.usbVoltageMv > 0) {
                    String.format(Locale.US, "%.2f V", snap.usbVoltageMv / 1000f)
                } else {
                    "--"
                }
                val settled = if (snap.usbSettledCurrentMa > 0) "${snap.usbSettledCurrentMa} mA" else "--"
                getString(R.string.battery_care_hero_plugged_fmt, vbus, settled)
            }
            else -> getString(R.string.battery_care_hero_idle_subtitle)
        }

        // 2. 3-Metric strip
        val curText = snap.currentNowMa?.let { ma ->
            val sign = if (ma > 0) "+" else ""
            val wText = snap.batteryPowerWatts?.let { w ->
                String.format(Locale.US, " • %.1fW", abs(w))
            } ?: ""
            "$sign$ma mA$wText"
        } ?: "--"
        metricPowerValue?.text = curText

        val vText = if (snap.voltageMv > 0) {
            val vNow = String.format(Locale.US, "%.2fV", snap.voltageMv / 1000f)
            if (snap.voltageOcvMv > 0) {
                val vOcv = String.format(Locale.US, "%.2fV", snap.voltageOcvMv / 1000f)
                "$vNow / $vOcv"
            } else {
                vNow
            }
        } else {
            "--"
        }
        metricVoltageValue?.text = vText

        val sohStr = if (snap.sohPct in 1..100) "${snap.sohPct}%" else "--"
        val tempStr = snap.tempC?.let { String.format(Locale.US, "%.1f°C", it) } ?: "--"
        metricHealthValue?.text = "$sohStr • $tempStr"

        // 3. Charger status & benchmark summaries
        updateChargerSectionSummaries(snap)

        // 4. SOC Drift & Calibration summaries
        updateCalibrationSectionSummaries(snap)

        // 5. Health audit summaries
        updateHealthSectionSummaries(snap, lastHealth)
    }

    private fun updateChargerSectionSummaries(snap: BatteryLiveSnapshot) {
        val lastChg = manager.loadLastChargerReport()
        chargerBenchmarkPref?.summary = if (lastChg != null && lastChg.verdict != FakeChargeVerdict.NOT_PLUGGED) {
            val verdictLabel = formatVerdictLabel(lastChg.verdict)
            val relTime = formatRelativeTime(lastChg.timestampMs)
            getString(
                R.string.battery_care_charger_bench_last_fmt,
                verdictLabel,
                String.format(Locale.US, "%.1f", lastChg.avgBatteryPowerW),
                lastChg.stabilityScore,
                relTime,
            )
        } else {
            getString(R.string.battery_care_charger_bench_summary)
        }

        liveChargerStatusPref?.summary = if (!snap.isPlugged) {
            getString(R.string.battery_care_live_charger_unplugged)
        } else {
            val sb = StringBuilder()
            sb.append(getString(R.string.battery_care_live_proto_fmt, snap.chargerProtocol ?: "USB"))
            if (snap.usbVoltageMv > 0) {
                sb.append(" • VBUS: ")
                sb.append(String.format(Locale.US, "%.2f V", snap.usbVoltageMv / 1000f))
            }
            if (snap.usbCurrentMa != null) {
                sb.append(" • USBIN: ${snap.usbCurrentMa} mA")
            }
            if (snap.usbSettledCurrentMa > 0) {
                sb.append("\n")
                sb.append(
                    getString(
                        R.string.battery_care_live_aicl_fmt,
                        snap.usbSettledCurrentMa,
                        if (snap.usbMaxCurrentMa > 0) snap.usbMaxCurrentMa else snap.usbSettledCurrentMa,
                    ),
                )
            }
            if (snap.moistureDetected > 0) {
                sb.append("\n")
                sb.append(getString(R.string.battery_care_live_moisture_warn))
            } else if (!snap.connectorHealth.isNullOrEmpty()) {
                sb.append("\n")
                sb.append(getString(R.string.battery_care_live_connector_fmt, snap.connectorHealth))
            }
            sb.toString()
        }

        val lastRecal = manager.getLastChargerRecalTimeMs()
        if (lastRecal > 0L) {
            renegotiatePref?.summary = getString(
                R.string.battery_care_renegotiate_last_fmt,
                formatRelativeTime(lastRecal),
            )
        } else {
            renegotiatePref?.summary = getString(R.string.battery_care_renegotiate_summary)
        }
    }

    private fun updateCalibrationSectionSummaries(snap: BatteryLiveSnapshot) {
        val driftStatus = when {
            snap.hasSignificantSocDrift -> getString(R.string.battery_care_drift_high)
            snap.hasModerateSocDrift -> getString(R.string.battery_care_drift_moderate)
            else -> getString(R.string.battery_care_drift_normal)
        }
        val parts = ArrayList<String>()
        if (snap.uiCapacityPct in 0..100) {
            parts.add("UI: ${snap.uiCapacityPct}%")
        }
        snap.rawCapacityPct?.let {
            parts.add("BMS Raw: ${String.format(Locale.US, "%.1f%%", it)}")
        }
        snap.ccSocPct?.let {
            parts.add("CC: ${String.format(Locale.US, "%.1f%%", it)}")
        }
        snap.ocvEstimatedPct?.let {
            parts.add("OCV: ${String.format(Locale.US, "%.0f%%", it)}")
        }
        socDriftPref?.summary = getString(
            R.string.battery_care_soc_drift_fmt,
            parts.joinToString("  •  "),
            String.format(Locale.US, "%.1f", snap.socDriftPct),
            driftStatus,
        )

        val lastFg = manager.getLastFgResetTimeMs()
        fgResetPref?.summary = if (lastFg > 0L) {
            getString(R.string.battery_care_fg_reset_last_fmt, formatRelativeTime(lastFg))
        } else {
            getString(R.string.battery_care_fg_reset_summary)
        }

        val lastStats = manager.getLastStatsResetTimeMs()
        resetStatsPref?.summary = if (lastStats > 0L) {
            getString(R.string.battery_care_reset_stats_last_fmt, formatRelativeTime(lastStats))
        } else {
            getString(R.string.battery_care_reset_stats_summary)
        }

        val cal = manager.loadGuidedCalibration()
        guidedCalPref?.summary = when (cal.stage) {
            GuidedCalibrationStage.DISCHARGING_TO_LOW ->
                getString(R.string.battery_care_cal_stage1_short_fmt, snap.uiCapacityPct)
            GuidedCalibrationStage.CHARGING_TO_SATURATION -> {
                if (cal.saturationStartedAtMs > 0L) {
                    val elapsedSec = ((System.currentTimeMillis() - cal.saturationStartedAtMs) / 1000L).toInt()
                    val remainMin = ((BatteryCareManager.SATURATION_HOLD_MS / 1000L - elapsedSec).coerceAtLeast(0L) + 59) / 60
                    getString(R.string.battery_care_cal_stage2_sat_fmt, remainMin.toInt())
                } else {
                    getString(R.string.battery_care_cal_stage2_short_fmt, snap.uiCapacityPct)
                }
            }
            GuidedCalibrationStage.RESTING_OCV ->
                getString(R.string.battery_care_cal_stage3_short)
            GuidedCalibrationStage.READY_TO_FINALIZE ->
                getString(R.string.battery_care_cal_stage_ready_short)
            GuidedCalibrationStage.COMPLETED ->
                if (cal.lastCompletedAtMs > 0L) {
                    getString(
                        R.string.battery_care_cal_completed_fmt,
                        formatRelativeTime(cal.lastCompletedAtMs),
                    )
                } else {
                    getString(R.string.battery_care_guided_summary)
                }
            GuidedCalibrationStage.IDLE -> getString(R.string.battery_care_guided_summary)
        }
    }

    private fun updateHealthSectionSummaries(
        snap: BatteryLiveSnapshot,
        lastHealth: HealthAuditReport?,
    ) {
        healthAuditPref?.summary = if (lastHealth != null) {
            getString(
                R.string.battery_care_health_audit_last_fmt,
                BatteryCareSummaryProvider.gradeLabel(requireContext(), lastHealth.grade),
                lastHealth.score,
                formatRelativeTime(lastHealth.timestampMs),
            )
        } else {
            getString(R.string.battery_care_health_audit_summary)
        }

        val lines = ArrayList<String>()
        if (snap.fullCapacityMah > 0 && snap.designCapacityMah > 0) {
            val pct = ((snap.fullCapacityMah * 100f) / snap.designCapacityMah).coerceAtMost(100f)
            lines.add(
                getString(
                    R.string.battery_care_detail_capacity_fmt,
                    snap.fullCapacityMah,
                    snap.designCapacityMah,
                    String.format(Locale.US, "%.1f", pct),
                ),
            )
        }
        if (snap.esrActualMohm > 0) {
            val nom = if (snap.esrNominalMohm > 0) "${snap.esrNominalMohm} mΩ" else "--"
            lines.add(getString(R.string.battery_care_detail_esr_fmt, snap.esrActualMohm, nom))
        }
        if (lastHealth != null && lastHealth.dynamicImpedanceMohm > 0) {
            lines.add(
                getString(R.string.battery_care_detail_dyn_imp_fmt, lastHealth.dynamicImpedanceMohm),
            )
        }
        if (snap.cycleCount >= 0) {
            val agePart = if (snap.battAgeLevel >= 0) " • Age Lv.${snap.battAgeLevel}" else ""
            lines.add(getString(R.string.battery_care_detail_cycles_fmt, snap.cycleCount) + agePart)
        }
        if (snap.chipOk == 1) {
            val authStr = if (snap.authenticStatus == 1) {
                getString(R.string.battery_care_auth_genuine)
            } else {
                getString(R.string.battery_care_auth_unverified)
            }
            lines.add(getString(R.string.battery_care_detail_auth_fmt, authStr))
        }
        if (snap.tempC != null) {
            val chgT = snap.chargerTempC?.let {
                " • IC: ${String.format(Locale.US, "%.1f°C", it)}"
            } ?: ""
            lines.add(
                getString(
                    R.string.battery_care_detail_temp_fmt,
                    String.format(Locale.US, "%.1f", snap.tempC),
                ) + chgT,
            )
        }
        healthDetailsPref?.summary = if (lines.isEmpty()) {
            getString(R.string.battery_care_detail_unavailable)
        } else {
            lines.joinToString("\n")
        }
    }

    private fun updateInteractiveEnabled(enabled: Boolean) {
        chargerBenchmarkPref?.isEnabled = enabled
        renegotiatePref?.isEnabled = enabled
        softResetPathPref?.isEnabled = enabled
        fgResetPref?.isEnabled = enabled
        guidedCalPref?.isEnabled = enabled
        resetStatsPref?.isEnabled = enabled
        resetLearnedCapPref?.isEnabled = enabled
        healthAuditPref?.isEnabled = enabled
        chipHealthCheck?.isEnabled = enabled
        chipChargerTest?.isEnabled = enabled
        chipFgReset?.isEnabled = enabled
        chipRenegotiate?.isEnabled = enabled
    }

    // ---- Actions & Dialogs ----

    private fun startHealthAudit() {
        if (manager.isBusy()) return
        activeOperationText = getString(R.string.battery_care_health_running_fmt, 0, 10)
        activeProgressFraction = 0.05f
        updateInteractiveEnabled(false)

        manager.runHealthAudit(
            onProgress = { step, total, snap ->
                if (!isAdded) return@runHealthAudit
                activeOperationText = getString(R.string.battery_care_health_running_fmt, step, total)
                activeProgressFraction = step.toFloat() / total.toFloat()
                renderSnapshot(snap)
            },
            onResult = { report ->
                activeOperationText = null
                activeProgressFraction = null
                if (!isAdded) return@runHealthAudit
                latestSnapshot?.let { renderSnapshot(it) }
                requestTileRefresh()
                showHealthReportDialog(report)
            },
        )
    }

    private fun showHealthReportDialog(report: HealthAuditReport) {
        val ctx = requireContext()
        val gradeStr = BatteryCareSummaryProvider.gradeLabel(ctx, report.grade)
        val sb = StringBuilder()
        sb.append(getString(R.string.battery_care_health_dialog_score_fmt, report.score, gradeStr))
        sb.append("\n\n")
        if (report.fullCapacityMah > 0 && report.designCapacityMah > 0) {
            sb.append(
                getString(
                    R.string.battery_care_detail_capacity_fmt,
                    report.fullCapacityMah,
                    report.designCapacityMah,
                    String.format(
                        Locale.US,
                        "%.1f",
                        ((report.fullCapacityMah * 100f) / report.designCapacityMah).coerceAtMost(100f),
                    ),
                ),
            ).append("\n")
        }
        if (report.esrActualMohm > 0) {
            val nom = if (report.esrNominalMohm > 0) "${report.esrNominalMohm} mΩ" else "--"
            sb.append(getString(R.string.battery_care_detail_esr_fmt, report.esrActualMohm, nom))
                .append("\n")
        }
        if (report.dynamicImpedanceMohm > 0) {
            sb.append(getString(R.string.battery_care_detail_dyn_imp_fmt, report.dynamicImpedanceMohm))
                .append("\n")
        }
        if (report.cycleCount >= 0) {
            sb.append(getString(R.string.battery_care_detail_cycles_fmt, report.cycleCount))
                .append("\n")
        }
        if (report.issues.isEmpty()) {
            sb.append("\n").append(getString(R.string.battery_care_health_no_issues))
        } else {
            sb.append("\n").append(getString(R.string.battery_care_findings_header)).append("\n")
            for (issue in report.issues) {
                sb.append("• ").append(formatHealthIssue(issue)).append("\n")
            }
        }

        val builder = AlertDialog.Builder(ctx)
            .setTitle(R.string.battery_care_health_dialog_title)
            .setMessage(sb.toString().trim())
            .setPositiveButton(android.R.string.ok, null)

        if (report.issues.contains(HealthIssue.SOC_DRIFT_DETECTED) && caps.hasFgReset) {
            builder.setNeutralButton(R.string.battery_care_chip_fg_reset) { _, _ ->
                confirmFuelGaugeReset()
            }
        }
        builder.show()
    }

    private fun startChargerBenchmark() {
        if (manager.isBusy()) return
        val snap = latestSnapshot ?: manager.captureSnapshot()
        if (!snap.isPlugged) {
            Toast.makeText(
                requireContext(),
                R.string.battery_care_plug_charger_first,
                Toast.LENGTH_SHORT,
            ).show()
            return
        }

        diagnosticView?.resetWaveform()
        activeOperationText = getString(R.string.battery_care_charger_running_fmt, 0, 15)
        activeProgressFraction = 0.03f
        updateInteractiveEnabled(false)

        manager.runChargerBenchmark(
            durationSamples = 30,
            intervalMs = 500L,
            onSample = { step, total, sample ->
                if (!isAdded) return@runChargerBenchmark
                val sec = (step / 2).coerceAtLeast(1)
                activeOperationText = getString(R.string.battery_care_charger_running_fmt, sec, total / 2)
                activeProgressFraction = step.toFloat() / total.toFloat()
                renderSnapshot(sample)
            },
            onResult = { report ->
                activeOperationText = null
                activeProgressFraction = null
                if (!isAdded) return@runChargerBenchmark
                latestSnapshot?.let { renderSnapshot(it) }
                requestTileRefresh()
                if (report.verdict == FakeChargeVerdict.NOT_PLUGGED) {
                    Toast.makeText(
                        requireContext(),
                        R.string.battery_care_charger_unplugged_aborted,
                        Toast.LENGTH_SHORT,
                    ).show()
                } else {
                    showChargerReportDialog(report)
                }
            },
        )
    }

    private fun showChargerReportDialog(report: ChargerDiagnosticReport) {
        val ctx = requireContext()
        val sb = StringBuilder()
        sb.append(getString(R.string.battery_care_chg_dialog_verdict_fmt, formatVerdictLabel(report.verdict)))
        sb.append("\n\n")
        sb.append(getString(R.string.battery_care_live_proto_fmt, report.protocol)).append("\n")
        sb.append(
            getString(
                R.string.battery_care_chg_dialog_power_fmt,
                String.format(Locale.US, "%.1f", report.avgBatteryPowerW),
                String.format(Locale.US, "%.1f", report.peakBatteryPowerW),
            ),
        ).append("\n")
        sb.append(
            getString(
                R.string.battery_care_chg_dialog_current_fmt,
                report.avgBatteryCurrentMa,
                report.minBatteryCurrentMa,
                report.maxBatteryCurrentMa,
            ),
        ).append("\n")
        if (report.avgUsbVoltageV > 0f) {
            sb.append(
                getString(
                    R.string.battery_care_chg_dialog_vbus_fmt,
                    String.format(Locale.US, "%.2f", report.avgUsbVoltageV),
                    String.format(Locale.US, "%.2f", report.minUsbVoltageV),
                ),
            ).append("\n")
        }
        sb.append(getString(R.string.battery_care_chg_dialog_stability_fmt, report.stabilityScore))
            .append("\n")
        if (report.efficiencyPct > 0) {
            sb.append(getString(R.string.battery_care_chg_dialog_eff_fmt, report.efficiencyPct))
                .append("\n")
        }

        if (report.reasons.isNotEmpty()) {
            sb.append("\n").append(getString(R.string.battery_care_findings_header)).append("\n")
            for (r in report.reasons) {
                sb.append("• ").append(formatFakeChargeReason(r)).append("\n")
            }
        }

        val builder = AlertDialog.Builder(ctx)
            .setTitle(R.string.battery_care_chg_dialog_title)
            .setMessage(sb.toString().trim())
            .setPositiveButton(android.R.string.ok, null)

        if ((report.verdict == FakeChargeVerdict.FAKE_OR_UNSTABLE ||
                report.verdict == FakeChargeVerdict.SLOW_WEAK_ADAPTER) &&
            caps.canRenegotiateCharger
        ) {
            builder.setNeutralButton(R.string.battery_care_notif_action_renegotiate) { _, _ ->
                startRenegotiateCharger()
            }
        }
        builder.show()
    }

    private fun startRenegotiateCharger() {
        if (manager.isBusy()) return
        val snap = latestSnapshot ?: manager.captureSnapshot()
        if (!snap.isPlugged) {
            Toast.makeText(
                requireContext(),
                R.string.battery_care_plug_charger_first,
                Toast.LENGTH_SHORT,
            ).show()
            return
        }
        activeOperationText = getString(R.string.battery_care_renegotiate_running)
        activeProgressFraction = 0.5f
        updateInteractiveEnabled(false)

        manager.renegotiateCharger { result ->
            activeOperationText = null
            activeProgressFraction = null
            if (!isAdded) return@renegotiateCharger
            latestSnapshot = result.after
            renderSnapshot(result.after)
            requestTileRefresh()
            showChargerBeforeAfterDialog(
                R.string.battery_care_renegotiate_title,
                result,
            )
        }
    }

    private fun confirmSoftResetPath() {
        val snap = latestSnapshot ?: manager.captureSnapshot()
        if (!snap.isPlugged) {
            Toast.makeText(
                requireContext(),
                R.string.battery_care_plug_charger_first,
                Toast.LENGTH_SHORT,
            ).show()
            return
        }
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.battery_care_soft_reset_title)
            .setMessage(R.string.battery_care_soft_reset_confirm_msg)
            .setPositiveButton(R.string.battery_care_proceed) { _, _ ->
                activeOperationText = getString(R.string.battery_care_soft_reset_running)
                activeProgressFraction = 0.5f
                updateInteractiveEnabled(false)
                manager.softResetChargerPath { result ->
                    activeOperationText = null
                    activeProgressFraction = null
                    if (!isAdded) return@softResetChargerPath
                    latestSnapshot = result.after
                    renderSnapshot(result.after)
                    requestTileRefresh()
                    showChargerBeforeAfterDialog(
                        R.string.battery_care_soft_reset_title,
                        result,
                    )
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showChargerBeforeAfterDialog(titleRes: Int, result: RecalibrationResult) {
        val b = result.before
        val a = result.after
        val msg = if (!result.success) {
            getString(R.string.battery_care_action_failed)
        } else {
            getString(
                R.string.battery_care_charger_compare_fmt,
                b.chargerProtocol ?: "USB",
                a.chargerProtocol ?: "USB",
                b.currentNowMa ?: 0,
                a.currentNowMa ?: 0,
                String.format(Locale.US, "%.1f", b.batteryPowerWatts ?: 0f),
                String.format(Locale.US, "%.1f", a.batteryPowerWatts ?: 0f),
                if (b.usbSettledCurrentMa > 0) "${b.usbSettledCurrentMa} mA" else "--",
                if (a.usbSettledCurrentMa > 0) "${a.usbSettledCurrentMa} mA" else "--",
            )
        }
        AlertDialog.Builder(requireContext())
            .setTitle(titleRes)
            .setMessage(msg)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun confirmFuelGaugeReset() {
        val snap = latestSnapshot ?: manager.captureSnapshot()
        val highLoad = snap.isPlugged || (snap.currentNowMa != null && abs(snap.currentNowMa) > 600)
        val msgRes = if (highLoad) {
            R.string.battery_care_fg_reset_confirm_plugged_msg
        } else {
            R.string.battery_care_fg_reset_confirm_msg
        }
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.battery_care_fg_reset_title)
            .setMessage(msgRes)
            .setPositiveButton(R.string.battery_care_proceed) { _, _ ->
                activeOperationText = getString(R.string.battery_care_fg_reset_running)
                activeProgressFraction = 0.55f
                updateInteractiveEnabled(false)
                manager.runFuelGaugeReset { result ->
                    activeOperationText = null
                    activeProgressFraction = null
                    if (!isAdded) return@runFuelGaugeReset
                    latestSnapshot = result.after
                    renderSnapshot(result.after)
                    requestTileRefresh()
                    showFuelGaugeBeforeAfterDialog(R.string.battery_care_fg_reset_title, result)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showFuelGaugeBeforeAfterDialog(titleRes: Int, result: RecalibrationResult) {
        val b = result.before
        val a = result.after
        val msg = if (!result.success) {
            getString(R.string.battery_care_action_failed)
        } else {
            getString(
                R.string.battery_care_fg_compare_fmt,
                b.uiCapacityPct,
                a.uiCapacityPct,
                b.rawCapacityPct?.let { String.format(Locale.US, "%.1f%%", it) } ?: "--",
                a.rawCapacityPct?.let { String.format(Locale.US, "%.1f%%", it) } ?: "--",
                if (b.voltageOcvMv > 0) String.format(Locale.US, "%.3f V", b.voltageOcvMv / 1000f) else "--",
                if (a.voltageOcvMv > 0) String.format(Locale.US, "%.3f V", a.voltageOcvMv / 1000f) else "--",
            )
        }
        AlertDialog.Builder(requireContext())
            .setTitle(titleRes)
            .setMessage(msg)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun showGuidedCalibrationDialog() {
        val ctx = requireContext()
        val snap = latestSnapshot ?: manager.captureSnapshot()
        val cal = manager.loadGuidedCalibration()

        val builder = AlertDialog.Builder(ctx)
            .setTitle(R.string.battery_care_guided_title)

        if (!cal.isActive) {
            builder.setMessage(R.string.battery_care_guided_intro_msg)
                .setPositiveButton(R.string.battery_care_guided_start) { _, _ ->
                    manager.startGuidedCalibration()
                    FakeChargeGuardMonitor.syncCalibrationWatcher(ctx)
                    renderSnapshot(manager.captureSnapshot())
                    Toast.makeText(ctx, R.string.battery_care_guided_started_toast, Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton(android.R.string.cancel, null)
        } else {
            val statusMsg = when (cal.stage) {
                GuidedCalibrationStage.DISCHARGING_TO_LOW ->
                    getString(R.string.battery_care_guided_step1_detail_fmt, snap.uiCapacityPct)
                GuidedCalibrationStage.CHARGING_TO_SATURATION ->
                    getString(
                        R.string.battery_care_guided_step2_detail_fmt,
                        snap.uiCapacityPct,
                        snap.currentNowMa ?: 0,
                    )
                GuidedCalibrationStage.RESTING_OCV ->
                    getString(R.string.battery_care_guided_step3_detail)
                GuidedCalibrationStage.READY_TO_FINALIZE ->
                    getString(R.string.battery_care_guided_ready_detail)
                else -> getString(R.string.battery_care_guided_intro_msg)
            }
            builder.setMessage(statusMsg)
            if (cal.stage == GuidedCalibrationStage.READY_TO_FINALIZE ||
                cal.stage == GuidedCalibrationStage.RESTING_OCV
            ) {
                builder.setPositiveButton(R.string.battery_care_guided_finalize) { _, _ ->
                    activeOperationText = getString(R.string.battery_care_fg_reset_running)
                    activeProgressFraction = 0.7f
                    updateInteractiveEnabled(false)
                    manager.finalizeGuidedCalibration { result ->
                        activeOperationText = null
                        activeProgressFraction = null
                        FakeChargeGuardMonitor.syncCalibrationWatcher(ctx)
                        if (!isAdded) return@finalizeGuidedCalibration
                        latestSnapshot = result.after
                        renderSnapshot(result.after)
                        requestTileRefresh()
                        showFuelGaugeBeforeAfterDialog(R.string.battery_care_guided_title, result)
                    }
                }
            } else {
                builder.setPositiveButton(android.R.string.ok, null)
            }
            builder.setNeutralButton(R.string.battery_care_guided_cancel_cycle) { _, _ ->
                manager.cancelGuidedCalibration()
                FakeChargeGuardMonitor.syncCalibrationWatcher(ctx)
                renderSnapshot(manager.captureSnapshot())
            }
        }
        builder.show()
    }

    private fun confirmResetBatteryStats() {
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.battery_care_reset_stats_title)
            .setMessage(R.string.battery_care_reset_stats_confirm_msg)
            .setPositiveButton(R.string.battery_care_proceed) { _, _ ->
                activeOperationText = getString(R.string.battery_care_reset_stats_running)
                activeProgressFraction = 0.6f
                updateInteractiveEnabled(false)
                manager.resetAndroidBatteryStats { ok ->
                    activeOperationText = null
                    activeProgressFraction = null
                    if (!isAdded) return@resetAndroidBatteryStats
                    latestSnapshot?.let { renderSnapshot(it) }
                    Toast.makeText(
                        requireContext(),
                        if (ok) R.string.battery_care_reset_stats_done else R.string.battery_care_action_failed,
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmResetLearnedCapacity() {
        val snap = latestSnapshot ?: manager.captureSnapshot()
        val msg = getString(
            R.string.battery_care_reset_cap_confirm_msg_fmt,
            if (snap.fullCapacityMah > 0) snap.fullCapacityMah else 0,
            if (snap.designCapacityMah > 0) snap.designCapacityMah else 5020,
        )
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.battery_care_reset_cap_title)
            .setMessage(msg)
            .setPositiveButton(R.string.battery_care_proceed) { _, _ ->
                activeOperationText = getString(R.string.battery_care_fg_reset_running)
                activeProgressFraction = 0.6f
                updateInteractiveEnabled(false)
                manager.resetLearnedCapacity { result ->
                    activeOperationText = null
                    activeProgressFraction = null
                    if (!isAdded) return@resetLearnedCapacity
                    latestSnapshot = result.after
                    renderSnapshot(result.after)
                    requestTileRefresh()
                    showFuelGaugeBeforeAfterDialog(R.string.battery_care_reset_cap_title, result)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showClearHistoryDialog() {
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.battery_care_clear_history_title)
            .setMessage(R.string.battery_care_clear_history_msg)
            .setPositiveButton(R.string.battery_care_clear_confirm) { _, _ ->
                manager.clearDiagnosticHistory()
                diagnosticView?.resetWaveform()
                latestSnapshot?.let { renderSnapshot(it) }
                requestTileRefresh()
                Toast.makeText(
                    requireContext(),
                    R.string.battery_care_clear_done,
                    Toast.LENGTH_SHORT,
                ).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ---- Label Helpers ----

    private fun formatVerdictLabel(verdict: FakeChargeVerdict): String = when (verdict) {
        FakeChargeVerdict.FAST_HEALTHY -> getString(R.string.battery_care_verdict_fast_healthy)
        FakeChargeVerdict.NORMAL_HEALTHY -> getString(R.string.battery_care_verdict_normal_healthy)
        FakeChargeVerdict.SLOW_WEAK_ADAPTER -> getString(R.string.battery_care_verdict_slow_weak)
        FakeChargeVerdict.FAKE_OR_UNSTABLE -> getString(R.string.battery_care_verdict_fake_unstable)
        FakeChargeVerdict.BYPASS_OR_LIMITED -> getString(R.string.battery_care_verdict_limited)
        FakeChargeVerdict.NOT_PLUGGED -> getString(R.string.battery_care_live_charger_unplugged)
    }

    private fun formatFakeChargeReason(reason: FakeChargeReason): String = when (reason) {
        FakeChargeReason.DRAINING_WHILE_PLUGGED -> getString(R.string.battery_care_reason_draining_plugged)
        FakeChargeReason.NET_ZERO_CURRENT -> getString(R.string.battery_care_reason_net_zero)
        FakeChargeReason.USB_FLOATING_ADAPTER -> getString(R.string.battery_care_reason_usb_floating)
        FakeChargeReason.VBUS_VOLTAGE_COLLAPSE -> getString(R.string.battery_care_reason_vbus_collapse)
        FakeChargeReason.AICL_CURRENT_COLLAPSE -> getString(R.string.battery_care_reason_aicl_collapse)
        FakeChargeReason.UNSTABLE_CURRENT_JITTER -> getString(R.string.battery_care_reason_unstable_jitter)
        FakeChargeReason.POOR_PATH_EFFICIENCY -> getString(R.string.battery_care_reason_poor_efficiency)
        FakeChargeReason.PORT_MOISTURE_DETECTED -> getString(R.string.battery_care_reason_moisture)
        FakeChargeReason.THERMAL_THROTTLING -> getString(R.string.battery_care_reason_thermal)
        FakeChargeReason.HIGH_SOC_TAPERING -> getString(R.string.battery_care_reason_high_soc)
        FakeChargeReason.BYPASS_CHARGING_ACTIVE -> getString(R.string.battery_care_reason_bypass)
    }

    private fun formatHealthIssue(issue: HealthIssue): String = when (issue) {
        HealthIssue.LOW_CAPACITY_SOH -> getString(R.string.battery_care_issue_low_soh)
        HealthIssue.HIGH_ESR_RESISTANCE -> getString(R.string.battery_care_issue_high_esr)
        HealthIssue.HIGH_VOLTAGE_SAG -> getString(R.string.battery_care_issue_voltage_sag)
        HealthIssue.HIGH_CYCLE_COUNT -> getString(R.string.battery_care_issue_high_cycles)
        HealthIssue.SOC_DRIFT_DETECTED -> getString(R.string.battery_care_issue_soc_drift)
        HealthIssue.THERMAL_ELEVATED -> getString(R.string.battery_care_issue_thermal)
        HealthIssue.MOISTURE_OR_PORT_ISSUE -> getString(R.string.battery_care_issue_moisture)
        HealthIssue.UNVERIFIED_CELL -> getString(R.string.battery_care_issue_unverified)
    }

    private fun formatRelativeTime(tsMs: Long): String = DateUtils.getRelativeTimeSpanString(
        tsMs,
        System.currentTimeMillis(),
        DateUtils.MINUTE_IN_MILLIS,
        DateUtils.FORMAT_ABBREV_RELATIVE,
    ).toString()

    private fun requestTileRefresh() {
        val ctx = context ?: return
        TileService.requestListeningState(
            ctx,
            ComponentName(ctx, BatteryCareTileService::class.java),
        )
    }

    companion object {
        private const val LIVE_POLL_INTERVAL_MS = 1000L

        private const val KEY_HERO = "battery_care_hero"
        private const val KEY_FAKE_CHARGE_GUARD = "battery_care_fake_charge_guard"
        private const val KEY_CHARGER_BENCHMARK = "battery_care_charger_benchmark"
        private const val KEY_LIVE_CHARGER_STATUS = "battery_care_live_charger_status"
        private const val KEY_CAT_CHARGING_RECAL = "battery_care_category_charging_recal"
        private const val KEY_RENEGOTIATE = "battery_care_renegotiate_charger"
        private const val KEY_SOFT_RESET_PATH = "battery_care_soft_reset_path"
        private const val KEY_SOC_DRIFT = "battery_care_soc_drift"
        private const val KEY_FG_RESET = "battery_care_fg_reset"
        private const val KEY_GUIDED_CAL = "battery_care_guided_calibration"
        private const val KEY_RESET_STATS = "battery_care_reset_stats"
        private const val KEY_RESET_LEARNED_CAP = "battery_care_reset_learned_cap"
        private const val KEY_HEALTH_AUDIT = "battery_care_health_audit"
        private const val KEY_HEALTH_DETAILS = "battery_care_health_details"
    }
}
