/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.resolution

import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.os.RemoteException
import android.os.SystemProperties
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.IWindowManager
import android.view.WindowManagerGlobal
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import org.lineageos.settings.utils.SysfsUtils

enum class CompositorPath {
    PANEL_NATIVE,
    HARDWARE_PANEL_MODE,
    MDP_HARDWARE,
    GPU_SUPERSAMPLED,
}

data class ResolutionOption(
    val id: String,
    val badge: String,
    val width: Int,
    val height: Int,
    val scaleFactor: Float,
    val recommendedDensity: Int,
    val compositorPath: CompositorPath,
    val refreshRateHz: Float,
    val hardwareModeId: Int? = null,
    val isCustom: Boolean = false,
) {
    val labelDimensions: String
        get() = "$width × $height"

    fun computePpi(diagonalInches: Float): Int {
        if (diagonalInches <= 0f) return 0
        return (hypot(width.toFloat(), height.toFloat()) / diagonalInches).roundToInt()
    }
}

data class VendorDisplayCapabilities(
    val panelName: String,
    val nativeWidth: Int,
    val nativeHeight: Int,
    val nativeDensity: Int,
    val currentBaseWidth: Int,
    val currentBaseHeight: Int,
    val currentBaseDensity: Int,
    val currentMode: Display.Mode?,
    val supportedHardwareModes: List<Display.Mode>,
    val refreshRateHz: Float,
    val diagonalInches: Float,
    val maxVirtualDisplayDim: Int,
    val maxGlTextureSize: Int,
    val sdeMixerLinewidth: Int,
    val maxSafeCustomWidth: Int,
    val drmSysfsModes: List<String>,
    val validatedOptions: List<ResolutionOption>,
) {
    val isForcedSizeActive: Boolean
        get() = currentBaseWidth != nativeWidth || currentBaseHeight != nativeHeight

    val aspectRatioString: String
        get() = simplifyRatio(nativeWidth, nativeHeight)

    companion object {
        private fun gcd(a: Int, b: Int): Int {
            var x = a
            var y = b
            while (y != 0) {
                val t = x % y
                x = y
                y = t
            }
            return x.coerceAtLeast(1)
        }

        private fun simplifyRatio(w: Int, h: Int): String {
            val d = gcd(w, h)
            return "${w / d}:${h / d}"
        }
    }
}

/**
 * Dynamically probes hardware Display.Modes, WindowManager base/initial metrics,
 * SurfaceFlinger virtual display cap, Adreno GL_MAX_TEXTURE_SIZE, and SM6250 SDM mixer bounds
 * to compute every compatible resolution for this panel and vendor stack.
 */
object VendorDisplayProbe {
    private const val TAG = "XiaomiParts.ResProbe"

    // Verified SM6250 atoll-sde.dtsi hardware limits
    const val SDE_MIXER_LINEWIDTH = 2560
    const val MIN_SAFE_WIDTH = 540
    const val CUSTOM_STEP_WIDTH = 36
    const val CUSTOM_STEP_HEIGHT = 80
    const val MIN_CDD_SW_DP = 320

    private const val FALLBACK_WIDTH = 1080
    private const val FALLBACK_HEIGHT = 2400
    private const val FALLBACK_DENSITY = 420
    private const val DEFAULT_MAX_VIRTUAL_DIM = 4096
    private const val DEFAULT_GL_MAX_TEX = 16384

    private data class CandidateTemplate(
        val id: String,
        val badge: String,
        val width: Int,
    )

    // Exact 9:20 spectrum (widths divisible by 18 so height = width * 20 / 9 is exact integer even px)
    private val CANDIDATE_PRESETS = listOf(
        CandidateTemplate("qhd_low", "qHD+", 540),
        CandidateTemplate("hd_plus", "HD+", 720),
        CandidateTemplate("hd_plus_plus", "HD++", 810),
        CandidateTemplate("fhd_minus", "FHD-", 900),
        CandidateTemplate("fhd_plus_native", "FHD+", 1080),
        CandidateTemplate("fhd_plus_plus", "FHD++", 1152),
        CandidateTemplate("qhd_plus", "QHD+", 1440),
    )

    @Volatile
    private var cachedMaxGlTexture: Int? = null

    data class QuickDisplayMetrics(
        val nativeWidth: Int,
        val nativeHeight: Int,
        val baseWidth: Int,
        val baseHeight: Int,
        val isForcedSize: Boolean,
    )

    /**
     * Fast Binder-only query for Settings dynamic summary & Quick Settings tile without
     * constructing an EGL probe context or enumerating preset options.
     */
    fun readQuickMetrics(context: Context): QuickDisplayMetrics {
        val wm: IWindowManager? = WindowManagerGlobal.getWindowManagerService()
        val display = context.getSystemService(DisplayManager::class.java)
            ?.getDisplay(Display.DEFAULT_DISPLAY)
        val initPt = Point()
        val basePt = Point()
        if (wm != null) {
            try {
                wm.getInitialDisplaySize(Display.DEFAULT_DISPLAY, initPt)
                wm.getBaseDisplaySize(Display.DEFAULT_DISPLAY, basePt)
            } catch (e: RemoteException) {
                Log.w(TAG, "Failed quick WindowManager query: ${e.message}")
            }
        }
        val mode = display?.mode
        val nativeW = initPt.x.takeIf { it > 0 } ?: mode?.physicalWidth ?: FALLBACK_WIDTH
        val nativeH = initPt.y.takeIf { it > 0 } ?: mode?.physicalHeight ?: FALLBACK_HEIGHT
        val baseW = basePt.x.takeIf { it > 0 } ?: nativeW
        val baseH = basePt.y.takeIf { it > 0 } ?: nativeH
        return QuickDisplayMetrics(
            nativeWidth = nativeW,
            nativeHeight = nativeH,
            baseWidth = baseW,
            baseHeight = baseH,
            isForcedSize = baseW != nativeW || baseH != nativeH,
        )
    }

    fun probe(context: Context): VendorDisplayCapabilities {
        val wm: IWindowManager? = WindowManagerGlobal.getWindowManagerService()
        val dm = context.getSystemService(DisplayManager::class.java)
        val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)

        val initPt = Point()
        val basePt = Point()
        var initDensity = FALLBACK_DENSITY
        var baseDensity = FALLBACK_DENSITY

        if (wm != null) {
            try {
                wm.getInitialDisplaySize(Display.DEFAULT_DISPLAY, initPt)
                wm.getBaseDisplaySize(Display.DEFAULT_DISPLAY, basePt)
                val dInit = wm.getInitialDisplayDensity(Display.DEFAULT_DISPLAY)
                val dBase = wm.getBaseDisplayDensity(Display.DEFAULT_DISPLAY)
                if (dInit > 0) initDensity = dInit
                if (dBase > 0) baseDensity = dBase
            } catch (e: RemoteException) {
                Log.w(TAG, "Failed querying IWindowManager metrics: ${e.message}")
            }
        }

        val currentMode = display?.mode
        val supportedHwModes = display?.supportedModes?.toList().orEmpty()
        val nativeW = when {
            initPt.x > 0 -> initPt.x
            currentMode != null -> currentMode.physicalWidth
            else -> FALLBACK_WIDTH
        }
        val nativeH = when {
            initPt.y > 0 -> initPt.y
            currentMode != null -> currentMode.physicalHeight
            else -> FALLBACK_HEIGHT
        }
        val baseW = if (basePt.x > 0) basePt.x else nativeW
        val baseH = if (basePt.y > 0) basePt.y else nativeH
        val refreshHz = currentMode?.refreshRate ?: 60f

        val realMetrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        display?.getRealMetrics(realMetrics)
        val diagInches = if (realMetrics.xdpi > 10f && realMetrics.ydpi > 10f) {
            val wInches = baseW / realMetrics.xdpi
            val hInches = baseH / realMetrics.ydpi
            val rawDiag = hypot(wInches, hInches)
            if (rawDiag in 4.0f..9.5f) rawDiag else 6.67f
        } else {
            6.67f
        }

        val maxVirtualDim = SystemProperties.getInt(
            "ro.surface_flinger.max_virtual_display_dimension",
            DEFAULT_MAX_VIRTUAL_DIM,
        ).coerceAtLeast(nativeH)
        val maxGlTex = probeGlMaxTextureSize()
        val vendorMaxLongEdge = min(maxVirtualDim, maxGlTex)

        val panelName = readPanelName()
        val drmModes = readDrmSysfsModes()

        val options = buildCompatibleOptions(
            nativeW = nativeW,
            nativeH = nativeH,
            nativeDensity = initDensity,
            defaultRefreshHz = refreshHz,
            supportedHwModes = supportedHwModes,
            vendorMaxLongEdge = vendorMaxLongEdge,
        )

        val maxSafeCustomW = min(
            1440,
            floorAlignedWidth(
                maxAllowedHeight = vendorMaxLongEdge,
                nativeW = nativeW,
                nativeH = nativeH,
            ),
        ).coerceAtLeast(nativeW)

        return VendorDisplayCapabilities(
            panelName = panelName,
            nativeWidth = nativeW,
            nativeHeight = nativeH,
            nativeDensity = initDensity,
            currentBaseWidth = baseW,
            currentBaseHeight = baseH,
            currentBaseDensity = baseDensity,
            currentMode = currentMode,
            supportedHardwareModes = supportedHwModes,
            refreshRateHz = refreshHz,
            diagonalInches = diagInches,
            maxVirtualDisplayDim = maxVirtualDim,
            maxGlTextureSize = maxGlTex,
            sdeMixerLinewidth = SDE_MIXER_LINEWIDTH,
            maxSafeCustomWidth = maxSafeCustomW,
            drmSysfsModes = drmModes,
            validatedOptions = options,
        )
    }

    private fun buildCompatibleOptions(
        nativeW: Int,
        nativeH: Int,
        nativeDensity: Int,
        defaultRefreshHz: Float,
        supportedHwModes: List<Display.Mode>,
        vendorMaxLongEdge: Int,
    ): List<ResolutionOption> {
        val result = ArrayList<ResolutionOption>()
        val nativeAspect = nativeW.toFloat() / nativeH.toFloat()

        // 1. Any distinct physical DSI modes exposed by kernel/vendor HAL
        val distinctHwModes = supportedHwModes.distinctBy {
            "${it.physicalWidth}x${it.physicalHeight}@${(it.refreshRate * 10).roundToInt()}"
        }
        val hasMultipleHwModes = distinctHwModes.size > 1
        if (hasMultipleHwModes) {
            for (mode in distinctHwModes) {
                val w = mode.physicalWidth
                val h = mode.physicalHeight
                val isNative = w == nativeW && h == nativeH &&
                    abs(mode.refreshRate - defaultRefreshHz) < 1f
                result.add(
                    ResolutionOption(
                        id = "hw_mode_${mode.modeId}",
                        badge = "${badgeForWidth(w)} · ${mode.refreshRate.roundToInt()}Hz",
                        width = w,
                        height = h,
                        scaleFactor = w.toFloat() / nativeW.toFloat(),
                        recommendedDensity = computeBaselineDensity(w, nativeW, nativeDensity),
                        compositorPath = if (isNative) {
                            CompositorPath.PANEL_NATIVE
                        } else {
                            CompositorPath.HARDWARE_PANEL_MODE
                        },
                        refreshRateHz = mode.refreshRate,
                        hardwareModeId = mode.modeId,
                    ),
                )
            }
        }

        // 2. Vendor-validated logical 9:20 resolutions mapped through SurfaceFlinger + WindowManager
        for (preset in CANDIDATE_PRESETS) {
            val w = preset.width
            val h = ((w.toLong() * nativeH.toLong()) / nativeW.toLong()).toInt()
            if (w < MIN_SAFE_WIDTH || h <= 0) continue
            if (max(w, h) > vendorMaxLongEdge) continue
            if (abs((w.toFloat() / h.toFloat()) - nativeAspect) > 0.002f) continue

            val isNative = (w == nativeW && h == nativeH)
            // Avoid duplicate entry if already added via distinct hardware modes at native size
            if (hasMultipleHwModes && result.any { it.width == w && it.height == h }) {
                continue
            }

            val recDpi = computeBaselineDensity(w, nativeW, nativeDensity)
            if (computeSwDp(w, recDpi) < MIN_CDD_SW_DP) continue

            val compPath = when {
                isNative -> CompositorPath.PANEL_NATIVE
                max(w, h) <= SDE_MIXER_LINEWIDTH -> CompositorPath.MDP_HARDWARE
                else -> CompositorPath.GPU_SUPERSAMPLED
            }

            result.add(
                ResolutionOption(
                    id = preset.id,
                    badge = preset.badge,
                    width = w,
                    height = h,
                    scaleFactor = w.toFloat() / nativeW.toFloat(),
                    recommendedDensity = recDpi,
                    compositorPath = compPath,
                    refreshRateHz = defaultRefreshHz,
                ),
            )
        }

        return result.sortedWith(compareBy<ResolutionOption> { it.width }.thenBy { it.refreshRateHz })
    }

    fun computeBaselineDensity(targetW: Int, nativeW: Int, nativeDensity: Int): Int {
        val raw = (nativeDensity.toFloat() * (targetW.toFloat() / nativeW.toFloat())).roundToInt()
        return (raw and 1.inv()).coerceAtLeast(160)
    }

    fun computeSwDp(widthPx: Int, densityDpi: Int): Int =
        ((widthPx * 160f) / densityDpi.coerceAtLeast(120)).roundToInt()

    fun buildCustomOption(width: Int, caps: VendorDisplayCapabilities): ResolutionOption {
        val safeW = width.coerceIn(MIN_SAFE_WIDTH, caps.maxSafeCustomWidth)
        val alignedStep = ((safeW - MIN_SAFE_WIDTH).toFloat() / CUSTOM_STEP_WIDTH).roundToInt()
        val w = (MIN_SAFE_WIDTH + alignedStep * CUSTOM_STEP_WIDTH)
            .coerceIn(MIN_SAFE_WIDTH, caps.maxSafeCustomWidth)
        val h = ((w.toLong() * caps.nativeHeight.toLong()) / caps.nativeWidth.toLong()).toInt()
        val dpi = computeBaselineDensity(w, caps.nativeWidth, caps.nativeDensity)
        val path = when {
            w == caps.nativeWidth && h == caps.nativeHeight -> CompositorPath.PANEL_NATIVE
            max(w, h) <= caps.sdeMixerLinewidth -> CompositorPath.MDP_HARDWARE
            else -> CompositorPath.GPU_SUPERSAMPLED
        }
        return ResolutionOption(
            id = "custom_${w}x${h}",
            badge = badgeForWidth(w),
            width = w,
            height = h,
            scaleFactor = w.toFloat() / caps.nativeWidth.toFloat(),
            recommendedDensity = dpi,
            compositorPath = path,
            refreshRateHz = caps.refreshRateHz,
            isCustom = true,
        )
    }

    fun badgeForWidth(w: Int): String = when {
        w <= 560 -> "qHD+"
        w <= 760 -> "HD+"
        w <= 840 -> "HD++"
        w <= 960 -> "FHD-"
        w == 1080 -> "FHD+"
        w <= 1220 -> "FHD++"
        w >= 1400 -> "QHD+"
        else -> "${w}p"
    }

    private fun floorAlignedWidth(maxAllowedHeight: Int, nativeW: Int, nativeH: Int): Int {
        val maxW = (maxAllowedHeight.toLong() * nativeW / nativeH).toInt()
        val steps = ((maxW - MIN_SAFE_WIDTH) / CUSTOM_STEP_WIDTH).coerceAtLeast(0)
        return MIN_SAFE_WIDTH + steps * CUSTOM_STEP_WIDTH
    }

    private fun readPanelName(): String {
        val raw = SysfsUtils.firstReadableNode(
            arrayOf(
                "/sys/class/drm/card0-DSI-1/panel_info",
                "/sys/devices/platform/soc/soc:qcom,dsi-display-primary/panel_info",
            ),
        )?.let { SysfsUtils.readLine(it) }?.lowercase().orEmpty()

        return when {
            raw.contains("ft8756") || raw.contains("huaxing") -> "Huaxing FT8756 IPS LCD (Video Mode)"
            raw.contains("nt36675") || raw.contains("tianma") -> "Tianma NT36675 IPS LCD (Video Mode)"
            else -> "SM6250 FHD+ IPS LCD (Video Mode)"
        }
    }

    private fun readDrmSysfsModes(): List<String> {
        val file = java.io.File("/sys/class/drm/card0-DSI-1/modes")
        if (!file.exists() || !file.canRead()) {
            return listOf("1080x2400")
        }
        return try {
            file.readLines().map { it.trim() }.filter { it.isNotEmpty() }
                .ifEmpty { listOf("1080x2400") }
        } catch (e: Exception) {
            listOf("1080x2400")
        }
    }

    private fun probeGlMaxTextureSize(): Int {
        cachedMaxGlTexture?.let { return it }
        val probed = runCatching {
            val dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (dpy === EGL14.EGL_NO_DISPLAY) return@runCatching DEFAULT_GL_MAX_TEX
            val vers = IntArray(2)
            if (!EGL14.eglInitialize(dpy, vers, 0, vers, 1)) return@runCatching DEFAULT_GL_MAX_TEX
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfig = IntArray(1)
            val attribs = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE,
            )
            if (!EGL14.eglChooseConfig(dpy, attribs, 0, configs, 0, 1, numConfig, 0) ||
                numConfig[0] == 0
            ) {
                return@runCatching DEFAULT_GL_MAX_TEX
            }
            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            val ctx = EGL14.eglCreateContext(dpy, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            val surfAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
            val surf = EGL14.eglCreatePbufferSurface(dpy, configs[0], surfAttribs, 0)
            if (ctx === EGL14.EGL_NO_CONTEXT || surf === EGL14.EGL_NO_SURFACE) {
                if (surf !== EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, surf)
                if (ctx !== EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx)
                return@runCatching DEFAULT_GL_MAX_TEX
            }
            EGL14.eglMakeCurrent(dpy, surf, surf, ctx)
            val maxTex = IntArray(1)
            GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, maxTex, 0)
            EGL14.eglMakeCurrent(
                dpy,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT,
            )
            EGL14.eglDestroySurface(dpy, surf)
            EGL14.eglDestroyContext(dpy, ctx)
            maxTex[0].takeIf { it >= 2048 } ?: DEFAULT_GL_MAX_TEX
        }.getOrDefault(DEFAULT_GL_MAX_TEX)

        cachedMaxGlTexture = probed
        return probed
    }
}
