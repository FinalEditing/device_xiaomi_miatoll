/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.clearspeaker

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import kotlin.math.ceil
import org.lineageos.settings.R

/**
 * Quick Settings tile for starting or stopping a 10-second Clear Speaker cycle
 * without opening Settings. Synchronizes live countdown state with [ClearSpeakerEngine].
 */
class ClearSpeakerTileService : TileService(), ClearSpeakerEngine.Listener {

    private var lastSecondDisplayed = -1
    private var lastWasRunning = false

    override fun onStartListening() {
        super.onStartListening()
        lastSecondDisplayed = -1
        ClearSpeakerEngine.getInstance(this).addListener(this)
    }

    override fun onStopListening() {
        super.onStopListening()
        ClearSpeakerEngine.getInstance(this).removeListener(this)
    }

    override fun onClick() {
        super.onClick()
        val engine = ClearSpeakerEngine.getInstance(this)
        if (engine.isRunning()) {
            engine.stop(StopReason.USER_CANCELLED)
            return
        }

        val outputs = engine.refreshOutputs()
        if (outputs.wiredHeadsetConnected) {
            Toast.makeText(this, R.string.clear_speaker_wired_blocked, Toast.LENGTH_SHORT).show()
            updateTile(engine.getStatus(), force = true)
            return
        }
        if (!outputs.hasAnyBuiltinSpeaker) {
            updateTile(engine.getStatus(), force = true)
            return
        }

        val prefs = ClearSpeakerPrefs(this)
        engine.start(
            requestedTarget = prefs.speakerTarget,
            mode = prefs.cleanMode,
            maxVolumeBoost = prefs.maxVolumeBoost,
            vibrationAssist = prefs.vibrationAssist,
        )
    }

    override fun onClearSpeakerStatusChanged(status: CleanStatus) {
        updateTile(status, force = false)
    }

    private fun updateTile(status: CleanStatus, force: Boolean) {
        val tile = qsTile ?: return
        val remainingSec = ceil(status.remainingMs / 1000.0).toInt().coerceAtLeast(1)

        // Throttle 50 Hz DSP updates to ~1 Hz tile updates unless running state changes
        if (!force && status.isRunning == lastWasRunning &&
            (!status.isRunning || remainingSec == lastSecondDisplayed)
        ) {
            return
        }
        lastWasRunning = status.isRunning
        lastSecondDisplayed = if (status.isRunning) remainingSec else -1

        tile.label = getString(R.string.clear_speaker_tile_label)

        when {
            status.outputs.wiredHeadsetConnected -> {
                tile.state = Tile.STATE_UNAVAILABLE
                tile.subtitle = getString(R.string.clear_speaker_tile_subtitle_wired)
            }
            !status.outputs.hasAnyBuiltinSpeaker -> {
                tile.state = Tile.STATE_UNAVAILABLE
                tile.subtitle = getString(R.string.clear_speaker_no_hardware)
            }
            status.isRunning -> {
                val targetLabel = when (status.activeTarget) {
                    SpeakerTarget.EARPIECE -> getString(R.string.clear_speaker_short_earpiece)
                    else -> getString(R.string.clear_speaker_short_bottom)
                }
                tile.state = Tile.STATE_ACTIVE
                tile.subtitle = getString(
                    R.string.clear_speaker_tile_subtitle_running_fmt,
                    remainingSec,
                    targetLabel,
                )
            }
            else -> {
                tile.state = Tile.STATE_INACTIVE
                tile.subtitle = getString(R.string.clear_speaker_tile_subtitle_idle)
            }
        }
        tile.updateTile()
    }
}
