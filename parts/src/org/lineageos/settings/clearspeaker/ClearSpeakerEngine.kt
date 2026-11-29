/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.lineageos.settings.clearspeaker

import android.content.ComponentName
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.service.quicksettings.TileService
import android.util.Log
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Real-time acoustic DSP and routing engine for cleaning the device's built-in speakers
 * (TAS2562 bottom loudspeaker and WCD937x top earpiece) over a 10-second cycle.
 */
class ClearSpeakerEngine private constructor(context: Context) {

    interface Listener {
        fun onClearSpeakerStatusChanged(status: CleanStatus)
    }

    private data class CleanPhase(
        val target: SpeakerTarget,
        val deviceInfo: AudioDeviceInfo,
        val durationMs: Long,
    )

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(AudioManager::class.java)
    private val vibrator: Vibrator? =
        appContext.getSystemService(VibratorManager::class.java)?.defaultVibrator
            ?.takeIf { it.hasVibrator() }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val lock = Any()
    private val running = AtomicBoolean(false)

    @Volatile
    private var stopRequested = false

    @Volatile
    private var requestedStopReason = StopReason.USER_CANCELLED

    @Volatile
    private var workerThread: Thread? = null

    @Volatile
    private var currentStatus = CleanStatus(outputs = queryDeviceOutputs())

    private var savedMusicVolume: Int = -1
    private var activeFocusRequest: AudioFocusRequest? = null
    private var deviceCallbackRegistered = false

    private val audioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            handleDeviceTopologyChanged()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            handleDeviceTopologyChanged()
        }
    }

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                if (running.get()) {
                    Log.i(TAG, "Audio focus interrupted ($focusChange), stopping cleanly")
                    stop(StopReason.FOCUS_LOST)
                }
            }
        }
    }

    fun hasVibrator(): Boolean = vibrator != null

    fun addListener(listener: Listener) {
        listeners.add(listener)
        synchronized(lock) {
            if (!deviceCallbackRegistered && listeners.isNotEmpty()) {
                audioManager?.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)
                deviceCallbackRegistered = true
            }
        }
        val snapshot = if (running.get()) currentStatus else currentStatus.copy(outputs = queryDeviceOutputs())
        currentStatus = snapshot
        listener.onClearSpeakerStatusChanged(snapshot)
    }

    fun removeListener(listener: Listener) {
        listeners.remove(listener)
        synchronized(lock) {
            if (deviceCallbackRegistered && listeners.isEmpty() && !running.get()) {
                audioManager?.unregisterAudioDeviceCallback(audioDeviceCallback)
                deviceCallbackRegistered = false
            }
        }
    }

    fun refreshOutputs(): DeviceOutputs {
        val outputs = queryDeviceOutputs()
        if (!running.get()) {
            val updated = currentStatus.copy(outputs = outputs)
            currentStatus = updated
            notifyListeners(updated)
        }
        return outputs
    }

    fun getStatus(): CleanStatus = currentStatus

    fun isRunning(): Boolean = running.get()

    fun start(
        requestedTarget: SpeakerTarget,
        mode: CleanMode,
        maxVolumeBoost: Boolean,
        vibrationAssist: Boolean,
    ): Boolean {
        val am = audioManager ?: return false
        synchronized(lock) {
            if (running.get()) {
                return false
            }

            val outputs = queryDeviceOutputs()
            if (outputs.wiredHeadsetConnected) {
                emitStopped(outputs, StopReason.WIRED_CONNECTED)
                return false
            }

            val phases = buildPhases(requestedTarget, outputs)
            if (phases.isEmpty()) {
                emitStopped(outputs, StopReason.NO_SPEAKER)
                return false
            }

            stopRequested = false
            requestedStopReason = StopReason.USER_CANCELLED
            running.set(true)

            savedMusicVolume = if (maxVolumeBoost) {
                runCatching { am.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(-1)
            } else {
                -1
            }

            requestTransientAudioFocus(am)
            if (maxVolumeBoost) {
                runCatching {
                    val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, maxVol, 0)
                }.onFailure { Log.w(TAG, "Failed to raise media volume", it) }
            }

            if (vibrationAssist) {
                startHapticAssist()
            }

            val totalMs = phases.sumOf { it.durationMs }
            val thread = Thread(
                { runCleaningSession(phases, totalMs, mode) },
                "ClearSpeaker-DSP",
            )
            workerThread = thread
            thread.start()
            return true
        }
    }

    fun stop(reason: StopReason = StopReason.USER_CANCELLED) {
        if (!running.get()) {
            return
        }
        requestedStopReason = reason
        stopRequested = true
    }

    private fun handleDeviceTopologyChanged() {
        val outputs = queryDeviceOutputs()
        if (running.get() && outputs.wiredHeadsetConnected) {
            Log.w(TAG, "Wired/USB headset connected during Clear Speaker, stopping immediately")
            stop(StopReason.WIRED_CONNECTED)
            return
        }
        if (!running.get()) {
            val updated = currentStatus.copy(outputs = outputs)
            currentStatus = updated
            notifyListeners(updated)
        }
    }

    private fun buildPhases(
        requestedTarget: SpeakerTarget,
        outputs: DeviceOutputs,
    ): List<CleanPhase> {
        val bottom = outputs.bottomSpeaker
        val earpiece = outputs.earpiece

        return when (requestedTarget) {
            SpeakerTarget.BOTH -> when {
                bottom != null && earpiece != null -> listOf(
                    CleanPhase(SpeakerTarget.BOTTOM, bottom, CleanStatus.PHASE_SPLIT_MS),
                    CleanPhase(SpeakerTarget.EARPIECE, earpiece, CleanStatus.PHASE_SPLIT_MS),
                )
                bottom != null -> listOf(
                    CleanPhase(SpeakerTarget.BOTTOM, bottom, CleanStatus.TOTAL_DURATION_MS),
                )
                earpiece != null -> listOf(
                    CleanPhase(SpeakerTarget.EARPIECE, earpiece, CleanStatus.TOTAL_DURATION_MS),
                )
                else -> emptyList()
            }
            SpeakerTarget.BOTTOM -> bottom?.let {
                listOf(CleanPhase(SpeakerTarget.BOTTOM, it, CleanStatus.TOTAL_DURATION_MS))
            }.orEmpty()
            SpeakerTarget.EARPIECE -> earpiece?.let {
                listOf(CleanPhase(SpeakerTarget.EARPIECE, it, CleanStatus.TOTAL_DURATION_MS))
            }.orEmpty()
        }
    }

    private fun runCleaningSession(
        phases: List<CleanPhase>,
        totalMs: Long,
        mode: CleanMode,
    ) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        var completionReason = StopReason.COMPLETED
        var elapsedBeforePhaseMs = 0L

        try {
            for ((index, phase) in phases.withIndex()) {
                if (stopRequested) {
                    completionReason = requestedStopReason
                    break
                }
                val phaseFailed = !playPhase(
                    phase = phase,
                    phaseIndex = index,
                    totalPhases = phases.size,
                    elapsedBeforePhaseMs = elapsedBeforePhaseMs,
                    totalSessionMs = totalMs,
                    mode = mode,
                )
                if (stopRequested) {
                    completionReason = requestedStopReason
                    break
                }
                if (phaseFailed) {
                    completionReason = StopReason.ERROR
                    break
                }
                elapsedBeforePhaseMs += phase.durationMs
                // Allow AudioFlinger and codec mixer path to settle cleanly between bottom and earpiece
                if (index < phases.lastIndex && !stopRequested) {
                    SystemClock.sleep(PHASE_SETTLE_MS)
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Unexpected error during Clear Speaker playback", t)
            completionReason = StopReason.ERROR
        } finally {
            cleanupSession(completionReason)
        }
    }

    /**
     * Generates and streams continuous phase-coherent PCM audio directly to [CleanPhase.deviceInfo].
     * Returns true if the phase ran to completion (or stopped by request), false if track failed.
     */
    private fun playPhase(
        phase: CleanPhase,
        phaseIndex: Int,
        totalPhases: Int,
        elapsedBeforePhaseMs: Long,
        totalSessionMs: Long,
        mode: CleanMode,
    ): Boolean {
        val minBufBytes = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBufBytes <= 0) {
            Log.e(TAG, "Invalid AudioTrack buffer size: $minBufBytes")
            return false
        }
        val chunkSamples = CHUNK_SAMPLES
        val trackBufferBytes = maxOf(minBufBytes, chunkSamples * BYTES_PER_SAMPLE * 4)

        val track = AudioTrack.Builder()
            .setAudioAttributes(audioAttributes)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(trackBufferBytes)
            .build()

        if (track.state != AudioTrack.STATE_INITIALIZED) {
            Log.e(TAG, "AudioTrack failed to initialize for ${phase.target}")
            track.release()
            return false
        }

        val routed = track.setPreferredDevice(phase.deviceInfo)
        if (!routed) {
            Log.w(TAG, "setPreferredDevice returned false for ${phase.target} (${phase.deviceInfo.type})")
        }

        val pcmBuffer = ShortArray(chunkSamples)
        val totalPhaseSamples = ((phase.durationMs * SAMPLE_RATE) / 1000L).toInt()
        val fadeSamples = ((FADE_MS * SAMPLE_RATE) / 1000).coerceAtLeast(1)
        val isEarpiece = phase.target == SpeakerTarget.EARPIECE

        var carrierPhase = 0.0
        var modPhase = 0.0
        var sampleIdx = 0

        try {
            track.play()
            requestTileRefresh()
            while (sampleIdx < totalPhaseSamples && !stopRequested) {
                val count = minOf(chunkSamples, totalPhaseSamples - sampleIdx)
                var lastHz = 165f
                var envAccum = 0f

                for (i in 0 until count) {
                    val globalSample = sampleIdx + i
                    val u = globalSample.toFloat() / totalPhaseSamples.toFloat()
                    val freq = computeInstantFrequencyHz(mode, isEarpiece, u)
                    lastHz = freq

                    val modRateHz = computePulseRateHz(mode, u)
                    carrierPhase += TWO_PI * freq / SAMPLE_RATE
                    if (carrierPhase > TWO_PI) carrierPhase -= TWO_PI
                    modPhase += TWO_PI * modRateHz / SAMPLE_RATE
                    if (modPhase > TWO_PI) modPhase -= TWO_PI

                    // Smooth fade-in and fade-out at phase boundaries prevents speaker click/pop
                    val boundaryFade = when {
                        globalSample < fadeSamples ->
                            0.5f * (1f - cos(PI.toFloat() * globalSample / fadeSamples))
                        totalPhaseSamples - globalSample <= fadeSamples ->
                            0.5f * (1f - cos(PI.toFloat() * (totalPhaseSamples - globalSample) / fadeSamples))
                        else -> 1f
                    }

                    val pulseEnvelope = 0.38f + 0.62f * (0.5f * (1f + sin(modPhase).toFloat()))
                    val envelope = boundaryFade * pulseEnvelope
                    envAccum += envelope

                    val fundamental = sin(carrierPhase)
                    val shaped = if (freq < 360f) {
                        // Odd-harmonic punch boosts membrane displacement without DC coil heating
                        val harmonics =
                            0.30 * sin(3.0 * carrierPhase) + 0.12 * sin(5.0 * carrierPhase)
                        tanh((fundamental + harmonics) * 1.15)
                    } else {
                        fundamental
                    }

                    val pcm = (shaped * envelope * MAX_AMPLITUDE)
                        .toInt()
                        .coerceIn(-Short.MAX_VALUE.toInt(), Short.MAX_VALUE.toInt())
                        .toShort()
                    pcmBuffer[i] = pcm
                }

                val written = track.write(pcmBuffer, 0, count, AudioTrack.WRITE_BLOCKING)
                if (written < 0) {
                    Log.e(TAG, "AudioTrack write error: $written")
                    return false
                }

                sampleIdx += count
                val phaseElapsedMs = (sampleIdx.toLong() * 1000L) / SAMPLE_RATE
                val totalElapsedMs = (elapsedBeforePhaseMs + phaseElapsedMs).coerceAtMost(totalSessionMs)
                val phaseProgress = sampleIdx.toFloat() / totalPhaseSamples.toFloat()

                val status = CleanStatus(
                    isRunning = true,
                    activeTarget = phase.target,
                    activePhaseIndex = phaseIndex,
                    totalPhases = totalPhases,
                    elapsedMs = totalElapsedMs,
                    totalMs = totalSessionMs,
                    currentHz = lastHz,
                    envelopeLevel = (envAccum / count.toFloat()).coerceIn(0f, 1f),
                    isSweepStage = isSweepStage(mode, phaseProgress),
                    outputs = queryDeviceOutputs(),
                    stopReason = null,
                )
                currentStatus = status
                notifyListeners(status)
            }
            // Wait briefly for buffered samples to drain naturally on full completion
            if (!stopRequested) {
                SystemClock.sleep(60L)
            }
            return true
        } finally {
            runCatching {
                track.pause()
                track.flush()
                track.stop()
            }
            track.release()
        }
    }

    /**
     * Computes instantaneous acoustic frequency across the 15 Hz - 20,000 Hz range.
     * Pure 0 Hz DC heats voice coils with zero mechanical excursion and is filtered by TAS2562,
     * so we start at sub-acoustic 15 Hz modulation and combine high-displacement resonance pulses
     * with a logarithmic broadband sweep up to 20 kHz (48 kHz sample rate supports up to 24 kHz).
     */
    private fun computeInstantFrequencyHz(
        mode: CleanMode,
        isEarpiece: Boolean,
        u: Float,
    ): Float {
        val minSweepHz = if (isEarpiece) 120f else 18f
        val maxSweepHz = if (isEarpiece) 18_500f else 20_000f
        val resonanceHz = if (isEarpiece) 215f else 165f

        return when (mode) {
            CleanMode.AUTO_PRO -> {
                if (u < 0.50f) {
                    // Stage 1: excursion pulse cycling (sub-bass -> peak displacement resonance -> mid-low)
                    val localU = u / 0.50f
                    resonanceHz + 55f * sin(2f * PI.toFloat() * localU * 2.5f)
                } else {
                    // Stage 2: full-spectrum logarithmic sweep to 20 kHz
                    val localU = (u - 0.50f) / 0.50f
                    logSweep(minSweepHz, maxSweepHz, localU)
                }
            }
            CleanMode.DEEP_PULSE -> {
                val baseLow = if (isEarpiece) 180f else 140f
                val span = if (isEarpiece) 90f else 85f
                baseLow + span * (0.5f + 0.5f * sin(2f * PI.toFloat() * u * 3f))
            }
            CleanMode.FULL_SWEEP -> {
                if (u < 0.72f) {
                    logSweep(if (isEarpiece) 90f else 15f, maxSweepHz, u / 0.72f)
                } else {
                    logSweep(maxSweepHz, if (isEarpiece) 90f else 15f, (u - 0.72f) / 0.28f)
                }
            }
        }
    }

    private fun isSweepStage(mode: CleanMode, u: Float): Boolean = when (mode) {
        CleanMode.AUTO_PRO -> u >= 0.50f
        CleanMode.DEEP_PULSE -> false
        CleanMode.FULL_SWEEP -> true
    }

    private fun computePulseRateHz(mode: CleanMode, u: Float): Float = when (mode) {
        CleanMode.DEEP_PULSE -> 8.5f
        CleanMode.FULL_SWEEP -> 11.0f
        CleanMode.AUTO_PRO -> if (u < 0.50f) 9.0f else 12.0f
    }

    private fun logSweep(fStart: Float, fEnd: Float, t: Float): Float {
        val clamped = t.coerceIn(0f, 1f)
        val ratio = (fEnd / fStart).toDouble()
        return (fStart * exp(clamped * ln(ratio))).toFloat()
    }

    private fun startHapticAssist() {
        val vib = vibrator ?: return
        runCatching {
            val timings = longArrayOf(0L, 140L, 90L, 180L, 110L)
            val amplitudes = if (vib.hasAmplitudeControl()) {
                intArrayOf(0, 210, 0, 255, 0)
            } else {
                intArrayOf(0, VibrationEffect.DEFAULT_AMPLITUDE, 0, VibrationEffect.DEFAULT_AMPLITUDE, 0)
            }
            vib.vibrate(
                VibrationEffect.createWaveform(timings, amplitudes, 0),
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
        }.onFailure { Log.w(TAG, "Failed to start haptic assist", it) }
    }

    private fun stopHapticAssist() {
        runCatching { vibrator?.cancel() }
    }

    private fun requestTransientAudioFocus(am: AudioManager) {
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(audioAttributes)
            .setAcceptsDelayedFocusGain(false)
            .setOnAudioFocusChangeListener(focusChangeListener, mainHandler)
            .build()
        activeFocusRequest = request
        am.requestAudioFocus(request)
    }

    private fun cleanupSession(reason: StopReason) {
        val am = audioManager
        synchronized(lock) {
            stopHapticAssist()
            if (am != null) {
                if (savedMusicVolume >= 0) {
                    runCatching {
                        am.setStreamVolume(AudioManager.STREAM_MUSIC, savedMusicVolume, 0)
                    }.onFailure { Log.w(TAG, "Failed to restore media volume", it) }
                    savedMusicVolume = -1
                }
                activeFocusRequest?.let { req ->
                    runCatching { am.abandonAudioFocusRequest(req) }
                }
                activeFocusRequest = null
            }
            running.set(false)
            stopRequested = false
            workerThread = null
            if (deviceCallbackRegistered && listeners.isEmpty()) {
                am?.unregisterAudioDeviceCallback(audioDeviceCallback)
                deviceCallbackRegistered = false
            }
        }
        emitStopped(queryDeviceOutputs(), reason)
    }

    private fun emitStopped(outputs: DeviceOutputs, reason: StopReason) {
        val status = CleanStatus(
            isRunning = false,
            activeTarget = null,
            activePhaseIndex = 0,
            totalPhases = 1,
            elapsedMs = if (reason == StopReason.COMPLETED) CleanStatus.TOTAL_DURATION_MS else 0L,
            totalMs = CleanStatus.TOTAL_DURATION_MS,
            currentHz = 0f,
            envelopeLevel = 0f,
            isSweepStage = false,
            outputs = outputs,
            stopReason = reason,
        )
        currentStatus = status
        notifyListeners(status)
        requestTileRefresh()
    }

    private fun requestTileRefresh() {
        runCatching {
            TileService.requestListeningState(
                appContext,
                ComponentName(appContext, ClearSpeakerTileService::class.java),
            )
        }
    }

    private fun notifyListeners(status: CleanStatus) {
        mainHandler.post {
            for (listener in listeners) {
                listener.onClearSpeakerStatusChanged(status)
            }
        }
    }

    private fun queryDeviceOutputs(): DeviceOutputs {
        val devices = audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS).orEmpty()
        var bottom: AudioDeviceInfo? = null
        var earpiece: AudioDeviceInfo? = null
        var wired = false
        var bluetooth = false

        for (device in devices) {
            when (device.type) {
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> if (bottom == null) bottom = device
                AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> if (earpiece == null) earpiece = device
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_USB_DEVICE -> wired = true
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_BLE_SPEAKER -> bluetooth = true
            }
        }

        return DeviceOutputs(
            bottomSpeaker = bottom,
            earpiece = earpiece,
            wiredHeadsetConnected = wired,
            bluetoothConnected = bluetooth,
        )
    }

    companion object {
        private const val TAG = "ClearSpeakerEngine"
        private const val SAMPLE_RATE = 48_000
        private const val CHUNK_SAMPLES = 960 // 20 ms chunks for responsive 50 Hz visual & timer updates
        private const val BYTES_PER_SAMPLE = 2
        private const val FADE_MS = 25
        private const val PHASE_SETTLE_MS = 40L
        private const val TWO_PI = 2.0 * PI
        private const val MAX_AMPLITUDE = 31_000.0

        @Volatile
        private var instance: ClearSpeakerEngine? = null

        fun getInstance(context: Context): ClearSpeakerEngine {
            return instance ?: synchronized(this) {
                instance ?: ClearSpeakerEngine(context.applicationContext).also { instance = it }
            }
        }
    }
}
