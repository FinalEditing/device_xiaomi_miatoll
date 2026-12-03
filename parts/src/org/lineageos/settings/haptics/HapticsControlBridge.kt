/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.haptics

import android.frameworks.vibrator.IVibratorControlService
import android.frameworks.vibrator.IVibratorController
import android.frameworks.vibrator.ScaleParam
import android.frameworks.vibrator.VibrationParam
import android.os.IBinder
import android.os.RemoteException
import android.os.ServiceManager
import android.util.Log
import java.util.concurrent.atomic.AtomicReference

/**
 * Persistent binder client to Android's framework IVibratorControlService.
 *
 * Registers an IVibratorController that applies exact 1%-step continuous adaptive scale
 * factors independently per usage channel (Ringtone, Notification, Alarm, Touch/UI, Media)
 * across the entire OS with sub-millisecond callback latency.
 */
object HapticsControlBridge {
    private const val TAG = "XiaomiParts.HapticsBridge"
    private const val SERVICE_NAME =
        "android.frameworks.vibrator.IVibratorControlService/default"

    private val lock = Any()
    private val cachedParams = AtomicReference<Array<VibrationParam>>(emptyArray())

    @Volatile
    private var service: IVibratorControlService? = null

    @Volatile
    private var registered = false

    private val deathRecipient = IBinder.DeathRecipient {
        Log.w(TAG, "IVibratorControlService binder died; resetting bridge state")
        synchronized(lock) {
            service = null
            registered = false
        }
    }

    private val controller: IVibratorController.Stub = object : IVibratorController.Stub() {
        override fun requestVibrationParams(
            typesMask: Int,
            deadlineElapsedRealtimeMillis: Long,
            requestToken: IBinder,
        ) {
            val svc = service ?: return
            try {
                // Immediately reply with cached per-channel ScaleParams (< 1 ms latency)
                svc.onRequestVibrationParamsComplete(requestToken, cachedParams.get())
            } catch (e: RemoteException) {
                Log.w(TAG, "Failed answering requestVibrationParams: ${e.message}")
            }
        }

        override fun getInterfaceVersion(): Int = IVibratorController.VERSION

        override fun getInterfaceHash(): String = IVibratorController.HASH
    }

    fun isActive(): Boolean = registered && service != null

    /**
     * Ensures our IVibratorController is bound and registered with VibratorControlService.
     */
    fun ensureConnected(): Boolean {
        synchronized(lock) {
            if (registered && service != null) {
                return true
            }
            return try {
                val binder = ServiceManager.checkService(SERVICE_NAME)
                if (binder == null) {
                    Log.w(TAG, "$SERVICE_NAME not available on this build")
                    false
                } else {
                    val svc = IVibratorControlService.Stub.asInterface(binder)
                    try {
                        binder.linkToDeath(deathRecipient, 0)
                    } catch (e: RemoteException) {
                        Log.w(TAG, "linkToDeath failed: ${e.message}")
                    }
                    svc.registerVibratorController(controller)
                    service = svc
                    registered = true
                    Log.i(TAG, "Registered IVibratorController with $SERVICE_NAME")
                    true
                }
            } catch (e: SecurityException) {
                Log.w(TAG, "SELinux/permission denied accessing $SERVICE_NAME: ${e.message}")
                false
            } catch (e: RemoteException) {
                Log.w(TAG, "RemoteException connecting to $SERVICE_NAME: ${e.message}")
                false
            } catch (e: Throwable) {
                Log.w(TAG, "Unexpected error connecting to $SERVICE_NAME: ${e.message}")
                false
            }
        }
    }

    /**
     * Pushes independent continuous ScaleParam factors for all 5 ScaleParam channel families.
     */
    fun applyChannelScales(config: HapticsConfig): Boolean {
        val params = arrayOf(
            buildScaleParam(
                ScaleParam.TYPE_RINGTONE,
                HapticsConfig.computeAdaptiveScale(config.ringPercent),
            ),
            buildScaleParam(
                ScaleParam.TYPE_NOTIFICATION,
                HapticsConfig.computeAdaptiveScale(config.notificationPercent),
            ),
            buildScaleParam(
                ScaleParam.TYPE_ALARM,
                HapticsConfig.computeAdaptiveScale(config.alarmPercent),
            ),
            buildScaleParam(
                ScaleParam.TYPE_INTERACTIVE,
                HapticsConfig.computeAdaptiveScale(config.touchPercent),
            ),
            buildScaleParam(
                ScaleParam.TYPE_MEDIA,
                HapticsConfig.computeAdaptiveScale(config.mediaPercent),
            ),
        )
        cachedParams.set(params)

        if (!ensureConnected()) {
            return false
        }

        synchronized(lock) {
            val svc = service ?: return false
            return try {
                svc.setVibrationParams(params, controller)
                true
            } catch (e: RemoteException) {
                Log.w(TAG, "setVibrationParams failed: ${e.message}")
                service = null
                registered = false
                false
            }
        }
    }

    /**
     * Clears adaptive scale overrides back to neutral (1.0x) for all channel types.
     */
    fun clearAllScales() {
        cachedParams.set(emptyArray())
        synchronized(lock) {
            val svc = service ?: return
            try {
                val allTypes = ScaleParam.TYPE_ALARM or
                    ScaleParam.TYPE_NOTIFICATION or
                    ScaleParam.TYPE_RINGTONE or
                    ScaleParam.TYPE_INTERACTIVE or
                    ScaleParam.TYPE_MEDIA
                svc.clearVibrationParams(allTypes, controller)
            } catch (e: RemoteException) {
                Log.w(TAG, "clearVibrationParams failed: ${e.message}")
            }
        }
    }

    private fun buildScaleParam(typesMask: Int, scale: Float): VibrationParam {
        val sp = ScaleParam().apply {
            this.typesMask = typesMask
            this.scale = scale
        }
        return VibrationParam().apply {
            setScale(sp)
        }
    }
}
