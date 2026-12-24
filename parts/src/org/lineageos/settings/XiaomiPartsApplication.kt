/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings

import android.app.Application
import org.lineageos.settings.batterycare.FakeChargeGuardMonitor
import org.lineageos.settings.haptics.HapticsManager

/**
 * Persistent application entrypoint for XiaomiParts.
 * Ensures the IVibratorControlService continuous per-channel scaling bridge and
 * event-driven fake-charging monitor are registered immediately on process startup
 * (including Direct Boot and process restarts).
 */
class XiaomiPartsApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        HapticsManager.getInstance(this).initializePersistentBridge()
        FakeChargeGuardMonitor.initialize(this)
    }
}
