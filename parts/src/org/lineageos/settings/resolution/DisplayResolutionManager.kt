/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.resolution

import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.RemoteException
import android.os.SystemClock
import android.os.UserHandle
import android.service.quicksettings.TileService
import android.util.Log
import android.view.Display
import android.view.IWindowManager
import android.view.WindowManagerGlobal
import kotlin.math.abs
import kotlin.math.roundToInt
import org.lineageos.settings.display.DisplaySummaryProvider

data class ResolutionSnapshot(
    val width: Int,
    val height: Int,
    val density: Int,
    val hardwareModeId: Int?,
    val optionId: String?,
)

/**
 * Applies validated hardware Display.Mode or WindowManager display size & density overrides
 * safely, preserving user display-zoom ratio, enforcing minimum smallest-width bounds,
 * and guarding unconfirmed resolution changes with a 15-second auto-revert watchdog.
 */
class DisplayResolutionManager private constructor(context: Context) {

    interface RevertListener {
        fun onPendingStateChanged()
    }

    private val appContext: Context = context.applicationContext
    private val prefs: SharedPreferences = appContext
        .createDeviceProtectedStorageContext()
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = LinkedHashSet<RevertListener>()

    private var pendingRollback: ResolutionSnapshot? = null
    private var pendingDeadlineElapsedMs: Long = 0L

    private val autoRevertRunnable = Runnable {
        val snap = pendingRollback ?: return@Runnable
        Log.w(TAG, "Confirmation timed out; auto-reverting to ${snap.width}x${snap.height}@${snap.density}")
        revertPending()
    }

    fun addRevertListener(listener: RevertListener) {
        listeners.add(listener)
    }

    fun removeRevertListener(listener: RevertListener) {
        listeners.remove(listener)
    }

    fun probe(): VendorDisplayCapabilities = VendorDisplayProbe.probe(appContext)

    fun isPreserveZoomEnabled(): Boolean = prefs.getBoolean(KEY_PRESERVE_ZOOM, true)

    fun setPreserveZoomEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_PRESERVE_ZOOM, enabled).apply()
    }

    fun getQuickToggleTarget(): Pair<Int, Int> {
        val w = prefs.getInt(KEY_QS_ALT_WIDTH, 720)
        val h = prefs.getInt(KEY_QS_ALT_HEIGHT, 1600)
        return Pair(w, h)
    }

    fun getPendingRemainingMs(): Long {
        if (pendingRollback == null) return 0L
        return (pendingDeadlineElapsedMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
    }

    fun hasPendingConfirmation(): Boolean =
        pendingRollback != null && getPendingRemainingMs() > 0L

    fun confirmPending() {
        mainHandler.removeCallbacks(autoRevertRunnable)
        pendingRollback = null
        pendingDeadlineElapsedMs = 0L
        clearPersistedRollback()
        notifyObservers()
        listeners.forEach { it.onPendingStateChanged() }
    }

    fun revertPending(): Boolean {
        val snap = pendingRollback ?: loadPersistedRollback() ?: return false
        mainHandler.removeCallbacks(autoRevertRunnable)
        pendingRollback = null
        pendingDeadlineElapsedMs = 0L
        clearPersistedRollback()
        val ok = applyRawState(
            targetW = snap.width,
            targetH = snap.height,
            targetDpi = snap.density,
            hardwareModeId = snap.hardwareModeId,
        )
        if (!snap.optionId.isNullOrBlank()) {
            prefs.edit().putString(KEY_ACTIVE_OPTION_ID, snap.optionId).apply()
        }
        notifyObservers()
        listeners.forEach { it.onPendingStateChanged() }
        return ok
    }

    /**
     * Applies a resolution option. Returns true if applied. When [requireConfirmation] is true
     * and the target isn't Native 1:1, arms a 15-second auto-revert watchdog.
     */
    fun applyOption(
        option: ResolutionOption,
        requireConfirmation: Boolean = true,
    ): Boolean {
        val caps = probe()
        val currentOption = findActiveOption(caps)

        val userZoom = if (isPreserveZoomEnabled()) {
            val currentBaseline = VendorDisplayProbe.computeBaselineDensity(
                caps.currentBaseWidth,
                caps.nativeWidth,
                caps.nativeDensity,
            )
            (caps.currentBaseDensity.toFloat() / currentBaseline.toFloat()).coerceIn(0.75f, 1.35f)
        } else {
            1.0f
        }

        val targetBaseline = VendorDisplayProbe.computeBaselineDensity(
            option.width,
            caps.nativeWidth,
            caps.nativeDensity,
        )
        var targetDpi = ((targetBaseline * userZoom).roundToInt() and 1.inv()).coerceAtLeast(160)
        // Enforce Android CDD sw >= 320dp safety limit
        val maxSafeDpiForCdd = ((option.width * 160f) / VendorDisplayProbe.MIN_CDD_SW_DP).toInt() and 1.inv()
        if (targetDpi > maxSafeDpiForCdd) {
            targetDpi = maxSafeDpiForCdd.coerceAtLeast(160)
        }

        val isExactNativeTarget = option.width == caps.nativeWidth &&
            option.height == caps.nativeHeight &&
            targetDpi == caps.nativeDensity

        if (caps.currentBaseWidth == option.width &&
            caps.currentBaseHeight == option.height &&
            caps.currentBaseDensity == targetDpi &&
            (option.hardwareModeId == null || caps.currentMode?.modeId == option.hardwareModeId)
        ) {
            return true
        }

        val snapshot = ResolutionSnapshot(
            width = caps.currentBaseWidth,
            height = caps.currentBaseHeight,
            density = caps.currentBaseDensity,
            hardwareModeId = caps.currentMode?.modeId,
            optionId = currentOption?.id,
        )

        val applied = applyRawState(
            targetW = option.width,
            targetH = option.height,
            targetDpi = targetDpi,
            hardwareModeId = option.hardwareModeId,
        )
        if (!applied) {
            return false
        }

        val editor = prefs.edit().putString(KEY_ACTIVE_OPTION_ID, option.id)
        if (!isExactNativeTarget && option.width != caps.nativeWidth) {
            editor.putInt(KEY_QS_ALT_WIDTH, option.width)
            editor.putInt(KEY_QS_ALT_HEIGHT, option.height)
        }
        editor.apply()

        if (requireConfirmation && option.compositorPath != CompositorPath.PANEL_NATIVE) {
            armWatchdog(snapshot)
        } else {
            confirmPending()
        }

        notifyObservers()
        return true
    }

    fun resetToNative(): Boolean {
        val caps = probe()
        val nativeOpt = caps.validatedOptions.firstOrNull {
            it.compositorPath == CompositorPath.PANEL_NATIVE
        } ?: ResolutionOption(
            id = "fhd_plus_native",
            badge = "FHD+",
            width = caps.nativeWidth,
            height = caps.nativeHeight,
            scaleFactor = 1f,
            recommendedDensity = caps.nativeDensity,
            compositorPath = CompositorPath.PANEL_NATIVE,
            refreshRateHz = caps.refreshRateHz,
        )
        mainHandler.removeCallbacks(autoRevertRunnable)
        pendingRollback = null
        pendingDeadlineElapsedMs = 0L
        clearPersistedRollback()
        val ok = applyRawState(
            targetW = nativeOpt.width,
            targetH = nativeOpt.height,
            targetDpi = nativeOpt.recommendedDensity,
            hardwareModeId = nativeOpt.hardwareModeId,
            forceExactReset = true,
        )
        prefs.edit().putString(KEY_ACTIVE_OPTION_ID, nativeOpt.id).apply()
        notifyObservers()
        listeners.forEach { it.onPendingStateChanged() }
        return ok
    }

    /**
     * Quick-toggles between Native (1080x2400) and the user's last non-native preset (default HD+ 720x1600).
     */
    fun toggleQuickPreset(): Boolean {
        val caps = probe()
        val atNative = !caps.isForcedSizeActive
        return if (atNative) {
            val (altW, altH) = getQuickToggleTarget()
            val targetOpt = caps.validatedOptions.firstOrNull { it.width == altW && it.height == altH }
                ?: caps.validatedOptions.firstOrNull { it.width == 720 }
                ?: VendorDisplayProbe.buildCustomOption(altW, caps)
            applyOption(targetOpt, requireConfirmation = false)
        } else {
            resetToNative()
        }
    }

    fun findActiveOption(caps: VendorDisplayCapabilities): ResolutionOption? {
        return caps.validatedOptions.firstOrNull { opt ->
            opt.width == caps.currentBaseWidth &&
                opt.height == caps.currentBaseHeight &&
                (opt.hardwareModeId == null ||
                    caps.supportedHardwareModes.size <= 1 ||
                    opt.hardwareModeId == caps.currentMode?.modeId)
        }
    }

    fun sanitizeOnBoot() {
        // Recover any unconfirmed resolution left behind by a reboot during countdown
        val unconfirmedRollback = loadPersistedRollback()
        if (unconfirmedRollback != null) {
            Log.w(TAG, "Recovering unconfirmed resolution rollback from prior session")
            clearPersistedRollback()
            applyRawState(
                targetW = unconfirmedRollback.width,
                targetH = unconfirmedRollback.height,
                targetDpi = unconfirmedRollback.density,
                hardwareModeId = unconfirmedRollback.hardwareModeId,
            )
            return
        }

        val caps = probe()
        if (!caps.isForcedSizeActive) {
            return
        }
        val aspectDelta = abs(
            (caps.currentBaseWidth.toFloat() / caps.currentBaseHeight.toFloat()) -
                (caps.nativeWidth.toFloat() / caps.nativeHeight.toFloat()),
        )
        val maxBound = caps.maxVirtualDisplayDim.coerceAtLeast(caps.nativeHeight)
        val swDp = VendorDisplayProbe.computeSwDp(caps.currentBaseWidth, caps.currentBaseDensity)
        if (caps.currentBaseWidth < VendorDisplayProbe.MIN_SAFE_WIDTH ||
            caps.currentBaseHeight > maxBound ||
            aspectDelta > 0.02f ||
            swDp < VendorDisplayProbe.MIN_CDD_SW_DP
        ) {
            Log.w(
                TAG,
                "Out-of-bounds display override (${caps.currentBaseWidth}x${caps.currentBaseHeight} " +
                    "@${caps.currentBaseDensity}); resetting to panel native",
            )
            resetToNative()
        }
    }

    private fun armWatchdog(snapshot: ResolutionSnapshot) {
        mainHandler.removeCallbacks(autoRevertRunnable)
        pendingRollback = snapshot
        pendingDeadlineElapsedMs = SystemClock.elapsedRealtime() + CONFIRM_TIMEOUT_MS
        persistRollback(snapshot)
        mainHandler.postDelayed(autoRevertRunnable, CONFIRM_TIMEOUT_MS)
        listeners.forEach { it.onPendingStateChanged() }
    }

    private fun applyRawState(
        targetW: Int,
        targetH: Int,
        targetDpi: Int,
        hardwareModeId: Int?,
        forceExactReset: Boolean = false,
    ): Boolean {
        val wm: IWindowManager = WindowManagerGlobal.getWindowManagerService() ?: return false
        val dm = appContext.getSystemService(DisplayManager::class.java)
        val userId = UserHandle.myUserId()

        return try {
            val initPt = Point()
            val curPt = Point()
            wm.getInitialDisplaySize(Display.DEFAULT_DISPLAY, initPt)
            wm.getBaseDisplaySize(Display.DEFAULT_DISPLAY, curPt)
            val initDpi = wm.getInitialDisplayDensity(Display.DEFAULT_DISPLAY).takeIf { it > 0 } ?: 420
            val nativeW = if (initPt.x > 0) initPt.x else 1080
            val nativeH = if (initPt.y > 0) initPt.y else 2400
            val curW = if (curPt.x > 0) curPt.x else nativeW

            if (hardwareModeId != null && dm != null) {
                val matchedMode = dm.getDisplay(Display.DEFAULT_DISPLAY)
                    ?.supportedModes
                    ?.firstOrNull { it.modeId == hardwareModeId }
                if (matchedMode != null) {
                    dm.setUserPreferredDisplayMode(Display.DEFAULT_DISPLAY, matchedMode, true)
                }
            }

            val isNativeSize = targetW == nativeW && targetH == nativeH
            val isNativeDpi = targetDpi == initDpi

            fun applySize() {
                if (isNativeSize || forceExactReset) {
                    wm.clearForcedDisplaySize(Display.DEFAULT_DISPLAY)
                } else {
                    wm.setForcedDisplaySize(Display.DEFAULT_DISPLAY, targetW, targetH)
                }
            }

            fun applyDensity() {
                if (isNativeDpi || (forceExactReset && isNativeSize)) {
                    wm.clearForcedDisplayDensityForUser(Display.DEFAULT_DISPLAY, userId)
                } else {
                    wm.setForcedDisplayDensityForUser(Display.DEFAULT_DISPLAY, targetDpi, userId)
                }
            }

            // Always order density vs size updates so effective swDp stays >= 320dp mid-transition
            if (targetW < curW) {
                applyDensity()
                applySize()
            } else {
                applySize()
                applyDensity()
            }

            Log.i(TAG, "Applied display mode: ${targetW}x$targetH @ ${targetDpi}dpi (hwMode=$hardwareModeId)")
            true
        } catch (e: RemoteException) {
            Log.e(TAG, "IPC error updating display metrics: ${e.message}")
            false
        } catch (e: SecurityException) {
            Log.e(TAG, "Permission error updating display metrics: ${e.message}")
            false
        }
    }

    private fun persistRollback(snap: ResolutionSnapshot) {
        prefs.edit()
            .putBoolean(KEY_PENDING_ACTIVE, true)
            .putInt(KEY_ROLLBACK_W, snap.width)
            .putInt(KEY_ROLLBACK_H, snap.height)
            .putInt(KEY_ROLLBACK_DPI, snap.density)
            .putInt(KEY_ROLLBACK_HW_MODE, snap.hardwareModeId ?: -1)
            .putString(KEY_ROLLBACK_OPT_ID, snap.optionId)
            .apply()
    }

    private fun loadPersistedRollback(): ResolutionSnapshot? {
        if (!prefs.getBoolean(KEY_PENDING_ACTIVE, false)) {
            return null
        }
        val w = prefs.getInt(KEY_ROLLBACK_W, -1)
        val h = prefs.getInt(KEY_ROLLBACK_H, -1)
        val dpi = prefs.getInt(KEY_ROLLBACK_DPI, -1)
        if (w <= 0 || h <= 0 || dpi <= 0) {
            return null
        }
        val hwMode = prefs.getInt(KEY_ROLLBACK_HW_MODE, -1).takeIf { it >= 0 }
        val optId = prefs.getString(KEY_ROLLBACK_OPT_ID, null)
        return ResolutionSnapshot(w, h, dpi, hwMode, optId)
    }

    private fun clearPersistedRollback() {
        prefs.edit().putBoolean(KEY_PENDING_ACTIVE, false).apply()
    }

    private fun notifyObservers() {
        DisplaySummaryProvider.notifyResolutionChanged(appContext)
        TileService.requestListeningState(
            appContext,
            ComponentName(appContext, DisplayResolutionTileService::class.java),
        )
    }

    companion object {
        private const val TAG = "XiaomiParts.ResMgr"
        private const val PREFS_NAME = "display_resolution_prefs"
        private const val KEY_ACTIVE_OPTION_ID = "active_option_id"
        private const val KEY_PRESERVE_ZOOM = "preserve_zoom"
        private const val KEY_QS_ALT_WIDTH = "qs_alt_width"
        private const val KEY_QS_ALT_HEIGHT = "qs_alt_height"

        private const val KEY_PENDING_ACTIVE = "pending_rollback_active"
        private const val KEY_ROLLBACK_W = "rollback_w"
        private const val KEY_ROLLBACK_H = "rollback_h"
        private const val KEY_ROLLBACK_DPI = "rollback_dpi"
        private const val KEY_ROLLBACK_HW_MODE = "rollback_hw_mode"
        private const val KEY_ROLLBACK_OPT_ID = "rollback_opt_id"

        const val CONFIRM_TIMEOUT_MS = 15_000L

        @Volatile
        private var instance: DisplayResolutionManager? = null

        fun getInstance(context: Context): DisplayResolutionManager {
            return instance ?: synchronized(this) {
                instance ?: DisplayResolutionManager(context).also { instance = it }
            }
        }
    }
}
