/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.batterycare

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.util.Log
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.lineageos.settings.R

/**
 * Zero-idle-drain event-driven monitor for fake/phantom charging and guided calibration milestones.
 *
 * Only runs a short 10-second verification window 25 seconds after [Intent.ACTION_POWER_CONNECTED].
 * Immediately cancels all work and clears alerts on [Intent.ACTION_POWER_DISCONNECTED].
 */
object FakeChargeGuardMonitor {
    private const val TAG = "XiaomiParts.FakeChgGuard"

    const val CHANNEL_ALERTS = "battery_care_alerts"
    const val CHANNEL_CALIBRATION = "battery_care_calibration"
    const val NOTIF_ID_FAKE_CHARGE = 4101
    const val NOTIF_ID_CALIBRATION = 4102

    private const val INITIAL_SETTLE_DELAY_SEC = 25L
    private const val SAMPLE_COUNT = 10
    private const val SAMPLE_INTERVAL_MS = 1000L

    private val registered = AtomicBoolean(false)
    private val batteryReceiverRegistered = AtomicBoolean(false)
    private val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "XiaomiParts-FakeChgGuard").apply { isDaemon = true }
    }

    @Volatile
    private var pendingCheck: ScheduledFuture<*>? = null

    @Volatile
    private var appContext: Context? = null

    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            val action = intent?.action ?: return
            when (action) {
                Intent.ACTION_POWER_CONNECTED -> onPowerConnected(context)
                Intent.ACTION_POWER_DISCONNECTED -> onPowerDisconnected(context)
            }
        }
    }

    private val calibrationBatteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            if (intent?.action != Intent.ACTION_BATTERY_CHANGED) return
            val manager = BatteryCareManager.getInstance(context)
            val progress = manager.loadGuidedCalibration()
            if (!progress.isActive) {
                syncCalibrationWatcher(context)
                return
            }
            scheduler.execute {
                val snap = manager.captureSnapshot()
                val reachedMilestone = manager.updateGuidedCalibrationIfActive(snap)
                if (reachedMilestone) {
                    postCalibrationMilestoneNotification(context, manager.loadGuidedCalibration())
                }
            }
        }
    }

    fun initialize(context: Context) {
        val ctx = context.applicationContext ?: context
        appContext = ctx
        ensureNotificationChannels(ctx)

        if (registered.compareAndSet(false, true)) {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_POWER_DISCONNECTED)
            }
            ctx.registerReceiver(powerReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            Log.i(TAG, "Registered power connection monitor")
        }

        syncCalibrationWatcher(ctx)
    }

    fun syncCalibrationWatcher(context: Context) {
        val ctx = context.applicationContext ?: context
        val active = BatteryCareManager.getInstance(ctx).loadGuidedCalibration().isActive
        if (active && batteryReceiverRegistered.compareAndSet(false, true)) {
            ctx.registerReceiver(
                calibrationBatteryReceiver,
                IntentFilter(Intent.ACTION_BATTERY_CHANGED),
                Context.RECEIVER_NOT_EXPORTED,
            )
            Log.i(TAG, "Enabled guided calibration battery listener")
        } else if (!active && batteryReceiverRegistered.compareAndSet(true, false)) {
            try {
                ctx.unregisterReceiver(calibrationBatteryReceiver)
            } catch (_: IllegalArgumentException) {
            }
            cancelNotification(ctx, NOTIF_ID_CALIBRATION)
            Log.i(TAG, "Disabled guided calibration battery listener")
        }
    }

    private fun onPowerConnected(context: Context) {
        val ctx = context.applicationContext ?: context
        val manager = BatteryCareManager.getInstance(ctx)
        if (!manager.loadConfig().fakeChargeGuardEnabled) return

        cancelPendingCheck()
        pendingCheck = scheduler.schedule(
            { runPostPlugVerification(ctx) },
            INITIAL_SETTLE_DELAY_SEC,
            TimeUnit.SECONDS,
        )
    }

    private fun onPowerDisconnected(context: Context) {
        val ctx = context.applicationContext ?: context
        cancelPendingCheck()
        BatteryCareManager.getInstance(ctx).clearActiveFakeChargeAlert()
        cancelNotification(ctx, NOTIF_ID_FAKE_CHARGE)

        // Advance guided calibration immediately if waiting to unplug for OCV rest
        scheduler.execute {
            val manager = BatteryCareManager.getInstance(ctx)
            val snap = manager.captureSnapshot()
            if (manager.updateGuidedCalibrationIfActive(snap)) {
                postCalibrationMilestoneNotification(ctx, manager.loadGuidedCalibration())
            }
        }
    }

    private fun cancelPendingCheck() {
        pendingCheck?.cancel(true)
        pendingCheck = null
    }

    private fun runPostPlugVerification(context: Context) {
        val manager = BatteryCareManager.getInstance(context)
        if (!manager.loadConfig().fakeChargeGuardEnabled) return
        if (manager.isBusy()) return

        val samples = ArrayList<BatteryLiveSnapshot>(SAMPLE_COUNT)
        for (i in 0 until SAMPLE_COUNT) {
            if (Thread.currentThread().isInterrupted) return
            val snap = BatteryCareNode.readSnapshot(context)
            if (!snap.isPlugged) return
            // Immediately abort if intentional protection/tapering is active
            if (snap.isBypassActive || snap.isInputSuspended ||
                snap.uiCapacityPct >= 95 || snap.status == BatteryManager.BATTERY_STATUS_FULL ||
                snap.isThermalThrottled
            ) {
                manager.clearActiveFakeChargeAlert()
                return
            }
            samples.add(snap)
            if (i < SAMPLE_COUNT - 1) {
                try {
                    Thread.sleep(SAMPLE_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    return
                }
            }
        }

        val report = manager.analyzeChargerSamples(samples)
        if (report.isFakeOrFaulty) {
            Log.w(TAG, "Fake/unstable charging detected: $report")
            manager.setActiveFakeChargeAlert(report)
            postFakeChargeNotification(context, report)
        } else {
            manager.clearActiveFakeChargeAlert()
            cancelNotification(context, NOTIF_ID_FAKE_CHARGE)
        }
    }

    fun ensureNotificationChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val alertChannel = NotificationChannel(
            CHANNEL_ALERTS,
            context.getString(R.string.battery_care_notif_channel_alerts),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = context.getString(R.string.battery_care_notif_channel_alerts_desc)
        }
        val calChannel = NotificationChannel(
            CHANNEL_CALIBRATION,
            context.getString(R.string.battery_care_notif_channel_calibration),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = context.getString(R.string.battery_care_notif_channel_calibration_desc)
        }
        nm.createNotificationChannel(alertChannel)
        nm.createNotificationChannel(calChannel)
    }

    fun postFakeChargeNotification(context: Context, report: ChargerDiagnosticReport) {
        ensureNotificationChannels(context)
        val nm = context.getSystemService(NotificationManager::class.java) ?: return

        val openIntent = Intent(context, BatteryCareActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            context,
            100,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val reasonText = formatPrimaryFakeReason(context, report)
        val body = context.getString(
            R.string.battery_care_notif_fake_body_fmt,
            reasonText,
            report.avgBatteryCurrentMa,
            String.format(Locale.US, "%.2f", report.avgUsbVoltageV),
        )

        val builder = Notification.Builder(context, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_battery_care)
            .setContentTitle(context.getString(R.string.battery_care_notif_fake_title))
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setContentIntent(openPi)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_STATUS)

        val caps = BatteryCareNode.probe()
        if (caps.canRenegotiateCharger) {
            val recalIntent = Intent(context, BatteryCareActionReceiver::class.java).apply {
                action = BatteryCareActionReceiver.ACTION_RENEGOTIATE_CHARGER
            }
            val recalPi = PendingIntent.getBroadcast(
                context,
                101,
                recalIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(
                Notification.Action.Builder(
                    null,
                    context.getString(R.string.battery_care_notif_action_renegotiate),
                    recalPi,
                ).build(),
            )
        }

        nm.notify(NOTIF_ID_FAKE_CHARGE, builder.build())
    }

    fun postCalibrationMilestoneNotification(
        context: Context,
        progress: GuidedCalibrationProgress,
    ) {
        ensureNotificationChannels(context)
        val nm = context.getSystemService(NotificationManager::class.java) ?: return

        val openIntent = Intent(context, BatteryCareActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            context,
            102,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val (titleRes, bodyRes) = when (progress.stage) {
            GuidedCalibrationStage.RESTING_OCV ->
                R.string.battery_care_cal_notif_unplug_title to R.string.battery_care_cal_notif_unplug_body
            GuidedCalibrationStage.READY_TO_FINALIZE ->
                R.string.battery_care_cal_notif_ready_title to R.string.battery_care_cal_notif_ready_body
            else -> return
        }

        val notif = Notification.Builder(context, CHANNEL_CALIBRATION)
            .setSmallIcon(R.drawable.ic_battery_care)
            .setContentTitle(context.getString(titleRes))
            .setContentText(context.getString(bodyRes))
            .setStyle(Notification.BigTextStyle().bigText(context.getString(bodyRes)))
            .setContentIntent(openPi)
            .setAutoCancel(true)
            .build()

        nm.notify(NOTIF_ID_CALIBRATION, notif)
    }

    fun cancelNotification(context: Context, id: Int) {
        context.getSystemService(NotificationManager::class.java)?.cancel(id)
    }

    fun formatPrimaryFakeReason(context: Context, report: ChargerDiagnosticReport): String {
        val primary = report.reasons.firstOrNull() ?: return context.getString(
            R.string.battery_care_reason_unstable_jitter,
        )
        return when (primary) {
            FakeChargeReason.DRAINING_WHILE_PLUGGED ->
                context.getString(R.string.battery_care_reason_draining_plugged)
            FakeChargeReason.NET_ZERO_CURRENT ->
                context.getString(R.string.battery_care_reason_net_zero)
            FakeChargeReason.USB_FLOATING_ADAPTER ->
                context.getString(R.string.battery_care_reason_usb_floating)
            FakeChargeReason.VBUS_VOLTAGE_COLLAPSE ->
                context.getString(R.string.battery_care_reason_vbus_collapse)
            FakeChargeReason.AICL_CURRENT_COLLAPSE ->
                context.getString(R.string.battery_care_reason_aicl_collapse)
            FakeChargeReason.UNSTABLE_CURRENT_JITTER ->
                context.getString(R.string.battery_care_reason_unstable_jitter)
            FakeChargeReason.POOR_PATH_EFFICIENCY ->
                context.getString(R.string.battery_care_reason_poor_efficiency)
            FakeChargeReason.PORT_MOISTURE_DETECTED ->
                context.getString(R.string.battery_care_reason_moisture)
            FakeChargeReason.THERMAL_THROTTLING ->
                context.getString(R.string.battery_care_reason_thermal)
            FakeChargeReason.HIGH_SOC_TAPERING ->
                context.getString(R.string.battery_care_reason_high_soc)
            FakeChargeReason.BYPASS_CHARGING_ACTIVE ->
                context.getString(R.string.battery_care_reason_bypass)
        }
    }
}
