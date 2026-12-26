package com.beatro.bandcontroller

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.Visualizer
import android.os.Handler
import android.os.Looper
import kotlin.math.hypot
import kotlin.math.sqrt

enum class AudioSyncSource(val label: String) {
    PHONE_AUDIO("Phone Audio"),
    MICROPHONE("Microphone")
}

enum class MusicSyncStyle(val label: String) {
    PULSE("Color Pulse"),
    PARTY_BEAT("Beat Colors"),
    BASS_GLOW("Smooth Meter")
}

/**
 * Real-time beat & bass energy detector supporting:
 * 1. PHONE_AUDIO: Android Visualizer(0) capturing the device's global audio output mix
 *    (works with Spotify / YouTube Music / headphones when supported by OEM).
 * 2. MICROPHONE: Low-pass bass-filtered AudioRecord PCM stream (universal fallback for
 *    phone speakers, Bluetooth speakers, or live concerts).
 */
class MusicBeatSyncEngine(
    private val listener: Listener
) {
    interface Listener {
        /** Called ~20–30x/sec on the main thread with normalized level (0..1), beat hit flag, and beat pulse (0..1). */
        fun onAudioFrame(level: Float, isBeat: Boolean, pulse: Float)
        fun onSourceActive(source: AudioSyncSource, note: String)
        fun onSilenceWarning(message: String)
        fun onError(message: String)
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var running = false

    @Volatile
    var sensitivity: Int = 60 // 1..100 (higher = triggers more easily)

    private var activeSource: AudioSyncSource = AudioSyncSource.PHONE_AUDIO
    private var visualizer: Visualizer? = null
    private var audioRecord: AudioRecord? = null
    private var micThread: Thread? = null

    // Adaptive beat detector state
    private val historySize = 26
    private val bassHistory = FloatArray(historySize)
    private var historyIndex = 0
    private var historyCount = 0
    private var lastBeatTimeMs = 0L
    private var pulseEnvelope = 0f
    private var smoothedLevel = 0f
    private var startedAtMs = 0L
    private var lastNonSilentMs = 0L
    private var silenceNotified = false

    // 2-pole low-pass filter state for mic bass extraction (~220 Hz @ 16 kHz)
    private var lp1 = 0f
    private var lp2 = 0f

    fun isRunning(): Boolean = running

    fun currentSource(): AudioSyncSource = activeSource

    fun start(preferredSource: AudioSyncSource) {
        stop()
        resetDetectorState()
        activeSource = preferredSource
        running = true
        startedAtMs = System.currentTimeMillis()
        lastNonSilentMs = startedAtMs

        when (preferredSource) {
            AudioSyncSource.PHONE_AUDIO -> {
                if (!startVisualizer()) {
                    // Automatically fall back to Microphone if Visualizer(0) is unavailable
                    activeSource = AudioSyncSource.MICROPHONE
                    mainHandler.post {
                        listener.onSourceActive(
                            AudioSyncSource.MICROPHONE,
                            "Phone audio hook unavailable — switched to Microphone"
                        )
                    }
                    startMicrophone()
                }
            }
            AudioSyncSource.MICROPHONE -> startMicrophone()
        }
    }

    fun stop() {
        running = false
        try {
            visualizer?.enabled = false
            visualizer?.setDataCaptureListener(null, 0, false, false)
            visualizer?.release()
        } catch (_: Throwable) {
        }
        visualizer = null

        try {
            audioRecord?.stop()
        } catch (_: Throwable) {
        }
        try {
            micThread?.join(250L)
        } catch (_: Throwable) {
        }
        micThread = null
        try {
            audioRecord?.release()
        } catch (_: Throwable) {
        }
        audioRecord = null
    }

    private fun resetDetectorState() {
        bassHistory.fill(0f)
        historyIndex = 0
        historyCount = 0
        lastBeatTimeMs = 0L
        pulseEnvelope = 0f
        smoothedLevel = 0f
        silenceNotified = false
        lp1 = 0f
        lp2 = 0f
    }

    private fun startVisualizer(): Boolean {
        return try {
            val vis = Visualizer(0)
            val range = Visualizer.getCaptureSizeRange()
            val captureSize = 1024.coerceIn(range[0], range[1])
            vis.captureSize = captureSize
            vis.scalingMode = Visualizer.SCALING_MODE_NORMALIZED

            val rate = Visualizer.getMaxCaptureRate().coerceAtMost(20_000) // ~20 Hz (milliHz)
            vis.setDataCaptureListener(
                object : Visualizer.OnDataCaptureListener {
                    override fun onWaveFormDataCapture(
                        visualizer: Visualizer?,
                        waveform: ByteArray?,
                        samplingRate: Int
                    ) {
                        // FFT callback drives our bass-weighted beat detector
                    }

                    override fun onFftDataCapture(
                        visualizer: Visualizer?,
                        fft: ByteArray?,
                        samplingRate: Int
                    ) {
                        if (!running || fft == null || fft.size < 16) return
                        processVisualizerFft(fft)
                    }
                },
                rate,
                false,
                true
            )
            vis.enabled = true
            visualizer = vis
            mainHandler.post {
                listener.onSourceActive(
                    AudioSyncSource.PHONE_AUDIO,
                    "Listening to phone music output (works with headphones!)"
                )
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun processVisualizerFft(fft: ByteArray) {
        // Android Visualizer FFT format: [DC, Nyquist, Re1, Im1, Re2, Im2, ...]
        // With captureSize=1024 at ~44.1/48 kHz, each bin is ~43-47 Hz.
        // Bins 1..7 cover ~45 Hz - 330 Hz (kick drum & bass guitar!).
        val maxBin = (fft.size / 2).coerceAtMost(64)
        var bassSum = 0f
        var totalSum = 0f
        var bassCount = 0

        for (bin in 1 until maxBin) {
            val re = fft[bin * 2].toFloat()
            val im = fft[bin * 2 + 1].toFloat()
            val mag = hypot(re.toDouble(), im.toDouble()).toFloat()
            totalSum += mag
            if (bin <= 7) {
                bassSum += mag * (if (bin <= 4) 1.4f else 1.0f)
                bassCount++
            }
        }

        val bassEnergy = if (bassCount > 0) (bassSum / bassCount) / 90f else 0f
        val overallEnergy = if (maxBin > 1) (totalSum / (maxBin - 1)) / 42f else 0f
        val combined = (bassEnergy * 0.78f + overallEnergy * 0.22f).coerceIn(0f, 2.5f)

        val now = System.currentTimeMillis()
        if (combined > 0.015f) {
            lastNonSilentMs = now
            silenceNotified = false
        } else if (!silenceNotified && (now - lastNonSilentMs) > 3500L) {
            silenceNotified = true
            mainHandler.post {
                listener.onSilenceWarning(
                    "No internal audio detected — play a song, or tap Microphone if your music app uses DRM/Dolby offload."
                )
            }
        }

        evaluateBeat(bassEnergy = combined, rawLevel = (combined * 1.15f).coerceIn(0f, 1f))
    }

    @SuppressLint("MissingPermission")
    private fun startMicrophone() {
        val sampleRate = 16_000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            running = false
            mainHandler.post { listener.onError("Unable to initialize microphone audio.") }
            return
        }

        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                (minBuf * 2).coerceAtLeast(2048)
            )
        } catch (e: Throwable) {
            running = false
            mainHandler.post { listener.onError("Microphone open failed: ${e.message}") }
            return
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            running = false
            mainHandler.post { listener.onError("Microphone permission denied or busy.") }
            return
        }

        audioRecord = record
        try {
            record.startRecording()
        } catch (e: Throwable) {
            record.release()
            audioRecord = null
            running = false
            mainHandler.post { listener.onError("Could not start microphone: ${e.message}") }
            return
        }

        mainHandler.post {
            listener.onSourceActive(
                AudioSyncSource.MICROPHONE,
                "Listening via Microphone (great for speakers & live music)"
            )
        }

        micThread = Thread({
            val frameSamples = 512 // ~32 ms @ 16 kHz (~31 FPS)
            val pcm = ShortArray(frameSamples)
            // 1st-order LPF alpha for ~220 Hz cutoff at 16 kHz: 2*pi*220 / (16000 + 2*pi*220) ≈ 0.08
            val alpha = 0.085f

            while (running) {
                val read = record.read(pcm, 0, frameSamples)
                if (read <= 0) continue

                var bassSq = 0.0
                var fullSq = 0.0
                for (i in 0 until read) {
                    val x = pcm[i] / 32768f
                    fullSq += (x * x)
                    // 2-pole cascaded low-pass isolates kick/bass punch
                    lp1 += alpha * (x - lp1)
                    lp2 += alpha * (lp1 - lp2)
                    bassSq += (lp2 * lp2)
                }

                val fullRms = sqrt(fullSq / read).toFloat()
                val bassRms = sqrt(bassSq / read).toFloat()

                // Scale so typical room/speaker playback lands nicely in 0..1.5
                val bassEnergy = (bassRms * 11.5f + fullRms * 2.2f).coerceIn(0f, 2.5f)
                val level = (bassRms * 8.5f + fullRms * 3.0f).coerceIn(0f, 1f)
                evaluateBeat(bassEnergy = bassEnergy, rawLevel = level)
            }
        }, "BeatroMicBeatThread").apply {
            priority = Thread.NORM_PRIORITY + 1
            start()
        }
    }

    private fun evaluateBeat(bassEnergy: Float, rawLevel: Float) {
        val now = System.currentTimeMillis()

        // Rolling mean + variance of recent bass energy
        var sum = 0f
        for (i in 0 until historyCount) sum += bassHistory[i]
        val avg = if (historyCount > 0) sum / historyCount else 0f

        var varSum = 0f
        for (i in 0 until historyCount) {
            val d = bassHistory[i] - avg
            varSum += d * d
        }
        val stdDev = if (historyCount > 4) sqrt((varSum / historyCount).toDouble()).toFloat() else 0f

        // Sensitivity 1..100 maps to threshold multiplier ~1.85 (strict) -> ~1.16 (sensitive)
        val sensNorm = sensitivity.coerceIn(1, 100) / 100f
        val mult = 1.85f - (sensNorm * 0.69f)
        val noiseFloor = 0.075f - (sensNorm * 0.048f) // 0.075 down to 0.027
        val cooldownMs = (210L - (sensNorm * 65f).toLong()).coerceIn(135L, 230L)

        val dynamicThreshold = (avg * mult + stdDev * 0.35f).coerceAtLeast(noiseFloor)
        val isBeat = historyCount >= 6 &&
            bassEnergy > dynamicThreshold &&
            (now - lastBeatTimeMs) >= cooldownMs

        // Store current frame in rolling buffer
        bassHistory[historyIndex] = bassEnergy
        historyIndex = (historyIndex + 1) % historySize
        if (historyCount < historySize) historyCount++

        if (isBeat) {
            lastBeatTimeMs = now
            pulseEnvelope = 1f
        } else {
            pulseEnvelope = (pulseEnvelope * 0.78f).let { if (it < 0.02f) 0f else it }
        }

        // Smooth level meter (fast rise, softer fall)
        smoothedLevel = if (rawLevel > smoothedLevel) {
            smoothedLevel * 0.35f + rawLevel * 0.65f
        } else {
            smoothedLevel * 0.76f + rawLevel * 0.24f
        }

        val emitLevel = smoothedLevel.coerceIn(0f, 1f)
        val emitPulse = pulseEnvelope.coerceIn(0f, 1f)
        mainHandler.post {
            if (running) {
                listener.onAudioFrame(emitLevel, isBeat, emitPulse)
            }
        }
    }
}
