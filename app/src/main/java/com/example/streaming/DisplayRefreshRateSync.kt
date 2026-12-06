package com.example.streaming

import android.app.Activity
import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.view.Display
import android.view.Surface

/**
 * Automatic high-refresh-rate display sync (`120Hz` / `90Hz` / `60Hz`) for silky-smooth
 * Zro live Compose UI and studio previews while keeping the RTMP video encoder independently
 * paced at `30fps` or `60fps` via monotonic frame timestamps.
 */
object DisplayRefreshRateSync {

    data class DisplayModeCandidate(
        val modeId: Int,
        val physicalWidth: Int,
        val physicalHeight: Int,
        val refreshRateHz: Float
    )

    /**
     * Pure selection algorithm picking the highest supported refresh rate matching the display's
     * active physical resolution (so we never accidentally downgrade resolution to get high Hz).
     */
    fun selectHighestRefreshRateMode(
        modes: List<DisplayModeCandidate>,
        currentWidth: Int,
        currentHeight: Int
    ): DisplayModeCandidate? {
        if (modes.isEmpty()) return null
        val sameRes = modes.filter {
            it.physicalWidth == currentWidth && it.physicalHeight == currentHeight
        }
        val pool = sameRes.ifEmpty { modes }
        return pool.maxByOrNull { it.refreshRateHz }
    }

    /**
     * Requests the device's highest native refresh rate (`120Hz` / `90Hz` / `60Hz`) on [activity]'s
     * window using `preferredDisplayModeId`. Returns the selected refresh rate in Hz.
     */
    @Suppress("DEPRECATION")
    fun applyHighestDisplayRefreshRate(activity: Activity): Float {
        return runCatching {
            val display: Display? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                activity.display
            } else {
                val dm = activity.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                dm?.getDisplay(Display.DEFAULT_DISPLAY) ?: activity.windowManager.defaultDisplay
            }
            if (display == null) return@runCatching 60f

            val currentMode = display.mode
            val candidates = display.supportedModes.map { m ->
                DisplayModeCandidate(
                    modeId = m.modeId,
                    physicalWidth = m.physicalWidth,
                    physicalHeight = m.physicalHeight,
                    refreshRateHz = m.refreshRate
                )
            }
            val best = selectHighestRefreshRateMode(
                modes = candidates,
                currentWidth = currentMode.physicalWidth,
                currentHeight = currentMode.physicalHeight
            ) ?: return@runCatching currentMode.refreshRate

            val params = activity.window.attributes
            if (params.preferredDisplayModeId != best.modeId || params.preferredRefreshRate != best.refreshRateHz) {
                params.preferredDisplayModeId = best.modeId
                params.preferredRefreshRate = best.refreshRateHz
                activity.window.attributes = params
            }
            best.refreshRateHz
        }.getOrDefault(60f)
    }

    /**
     * Hints the target frame rate on a [Surface] (API 30+) so encoder input surfaces stay
     * cleanly decoupled at 30/60 FPS while UI surfaces render at up to 120Hz.
     */
    fun applySurfaceFrameRate(surface: Surface?, fps: Float) {
        if (surface == null || !surface.isValid || fps <= 0f) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                surface.setFrameRate(fps, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
            }
        }
    }
}
