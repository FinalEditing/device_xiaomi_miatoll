/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.batterycare

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import java.util.Locale
import org.lineageos.settings.R

/**
 * Handles direct notification actions (such as triggering APSD + AICL charger re-negotiation
 * directly from a Fake-Charging Alert notification).
 */
class BatteryCareActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_RENEGOTIATE_CHARGER) return

        val pendingResult = goAsync()
        val appContext = context.applicationContext ?: context
        FakeChargeGuardMonitor.cancelNotification(appContext, FakeChargeGuardMonitor.NOTIF_ID_FAKE_CHARGE)

        BatteryCareManager.getInstance(appContext).renegotiateCharger { result ->
            try {
                val msg = if (result.success) {
                    val afterMa = result.after.currentNowMa ?: 0
                    val afterW = result.after.batteryPowerWatts ?: 0f
                    val proto = result.after.chargerProtocol ?: "USB"
                    appContext.getString(
                        R.string.battery_care_renegotiate_toast_done_fmt,
                        proto,
                        afterMa,
                        String.format(Locale.US, "%.1f", afterW),
                    )
                } else {
                    appContext.getString(R.string.battery_care_action_failed)
                }
                Toast.makeText(appContext, msg, Toast.LENGTH_LONG).show()
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val ACTION_RENEGOTIATE_CHARGER = "org.lineageos.settings.batterycare.ACTION_RENEGOTIATE"
    }
}
