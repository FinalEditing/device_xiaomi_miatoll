/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import org.lineageos.settings.antiflicker.AntiFlickerManager
import org.lineageos.settings.batterycare.BatteryCareManager
import org.lineageos.settings.haptics.HapticsManager
import org.lineageos.settings.kcal.KcalManager
import org.lineageos.settings.kcal.KcalSettingsActivity
import org.lineageos.settings.kcal.KcalTileService
import org.lineageos.settings.kcal.KcalUtils
import org.lineageos.settings.resolution.DisplayResolutionManager

/**
 * Probes kernel KCAL support dynamically on every boot (Direct Boot + full boot),
 * toggling KCAL Settings & Quick Settings Tile visibility and restoring saved display states.
 */
class BootCompletedReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_LOCKED_BOOT_COMPLETED &&
            action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }

        val kcalSupported = KcalUtils.isKcalSupported()
        Log.i(TAG, "onReceive($action): KCAL supported=$kcalSupported")

        setComponentEnabled(context, KcalSettingsActivity::class.java, kcalSupported)
        setComponentEnabled(context, KcalTileService::class.java, kcalSupported)

        if (kcalSupported) {
            KcalManager.getInstance(context).restoreOnBoot()
        }

        AntiFlickerManager.getInstance(context).restoreOnBoot()
        HapticsManager.getInstance(context).restoreOnBoot()
        BatteryCareManager.getInstance(context).restoreSafetyStateOnBoot()

        if (action != Intent.ACTION_LOCKED_BOOT_COMPLETED) {
            DisplayResolutionManager.getInstance(context).sanitizeOnBoot()
        }
    }

    companion object {
        private const val TAG = "XiaomiParts.Boot"

        fun setComponentEnabled(context: Context, cls: Class<*>, enabled: Boolean) {
            val pm = context.packageManager
            val component = ComponentName(context, cls)
            val targetState = if (enabled) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
            if (pm.getComponentEnabledSetting(component) != targetState) {
                pm.setComponentEnabledSetting(component, targetState, PackageManager.DONT_KILL_APP)
            }
        }
    }
}
