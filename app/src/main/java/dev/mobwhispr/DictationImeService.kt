package dev.mobwhispr

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.inputmethodservice.InputMethodService
import android.widget.Button
import android.widget.TextView
import kotlin.math.abs

class DictationImeService : InputMethodService() {
    private enum class State {
        NEEDS_SETUP,
        IDLE,
        RECORDING,
        TRANSCRIBING,
        ERROR,
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var captureSession = 0

    @Volatile
    private var audioRecord: AudioRecord? = null

    private lateinit var micButton: Button
    private lateinit var statusText: TextView
    private var state = State.NEEDS_SETUP

    @SuppressLint("InflateParams")
    override fun onCreateInputView(): View {
        val view = layoutInflater.inflate(R.layout.keyboard, null)
        micButton = view.findViewById(R.id.mic_button)
        statusText = view.findViewById(R.id.status_text)
        micButton.setOnClickListener { onMicClicked() }
        refreshSetupState()
        return view
    }

    override fun onWindowShown() {
        super.onWindowShown()
        if (::micButton.isInitialized && state != State.RECORDING) {
            refreshSetupState()
        }
    }

    override fun onWindowHidden() {
        cancelCapture()
        super.onWindowHidden()
    }

    override fun onFinishInput() {
        cancelCapture()
        super.onFinishInput()
    }

    private fun onMicClicked() {
        when (state) {
            State.NEEDS_SETUP -> openSettings()
            State.IDLE -> startCapture()
            State.ERROR -> render(State.IDLE)
            State.RECORDING, State.TRANSCRIBING -> Unit
        }
    }

    private fun refreshSetupState() {
        render(if (hasMicrophonePermission()) State.IDLE else State.NEEDS_SETUP)
    }

    private fun hasMicrophonePermission(): Boolean =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun openSettings() {
        startActivity(
            Intent(this, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    @SuppressLint("MissingPermission")
    private fun startCapture() {
        if (!hasMicrophonePermission()) {
            render(State.NEEDS_SETUP)
            return
        }

        val minimumBufferSize = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minimumBufferSize <= 0) {
            Log.e(TAG, "AudioRecord reported an invalid minimum buffer size: $minimumBufferSize")
            render(State.ERROR)
            return
        }

        val bufferSize = maxOf(minimumBufferSize, READ_BUFFER_SAMPLES * Short.SIZE_BYTES)
        val recorder = try {
            AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE_HZ)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(bufferSize)
                .build()
        } catch (error: RuntimeException) {
            Log.e(TAG, "Could not create AudioRecord", error)
            render(State.ERROR)
            return
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord did not initialize")
            recorder.release()
            render(State.ERROR)
            return
        }

        val session = ++captureSession
        audioRecord = recorder
        render(State.RECORDING)
        Thread({ captureThreeSeconds(recorder, session) }, "MobWhispr-audio").start()
    }

    private fun captureThreeSeconds(recorder: AudioRecord, session: Int) {
        val samples = ShortArray(READ_BUFFER_SAMPLES)
        var samplesRead = 0
        var nonZeroSamples = 0
        var peakAmplitude = 0
        var readError: Throwable? = null

        try {
            recorder.startRecording()
            while (session == captureSession && samplesRead < TARGET_SAMPLE_COUNT) {
                val requested = minOf(samples.size, TARGET_SAMPLE_COUNT - samplesRead)
                val count = recorder.read(samples, 0, requested, AudioRecord.READ_BLOCKING)
                if (count < 0) {
                    throw IllegalStateException("AudioRecord read failed with code $count")
                }
                for (index in 0 until count) {
                    val amplitude = abs(samples[index].toInt())
                    if (amplitude != 0) nonZeroSamples++
                    if (amplitude > peakAmplitude) peakAmplitude = amplitude
                }
                samplesRead += count
            }
        } catch (error: Throwable) {
            if (session == captureSession) readError = error
        } finally {
            try {
                recorder.stop()
            } catch (_: IllegalStateException) {
                // The recorder may already be stopped during an IME lifecycle change.
            }
            recorder.release()
            if (audioRecord === recorder) audioRecord = null
        }

        if (session != captureSession) return
        Log.i(
            TAG,
            "Microphone spike captured $samplesRead samples; " +
                "$nonZeroSamples were non-zero; peak amplitude was $peakAmplitude",
        )
        mainHandler.post {
            if (session != captureSession) return@post
            if (readError == null && samplesRead == TARGET_SAMPLE_COUNT && nonZeroSamples > 0) {
                currentInputConnection?.commitText(SPIKE_RESULT_TEXT, 1)
                render(State.IDLE)
            } else {
                if (readError != null) Log.e(TAG, "Microphone capture failed", readError)
                render(State.ERROR)
            }
        }
    }

    private fun cancelCapture() {
        if (state != State.RECORDING) return
        captureSession++
        try {
            audioRecord?.stop()
        } catch (_: IllegalStateException) {
            // The worker thread may have stopped it first.
        }
        if (::micButton.isInitialized) refreshSetupState()
    }

    private fun render(newState: State) {
        state = newState
        micButton.isEnabled = newState != State.RECORDING && newState != State.TRANSCRIBING
        micButton.setText(
            when (newState) {
                State.NEEDS_SETUP -> R.string.mic_settings
                State.IDLE -> R.string.mic_start
                State.RECORDING -> R.string.mic_recording
                State.TRANSCRIBING -> R.string.mic_recording
                State.ERROR -> R.string.mic_retry
            },
        )
        statusText.setText(
            when (newState) {
                State.NEEDS_SETUP -> R.string.status_setup_required
                State.IDLE -> R.string.status_ready
                State.RECORDING -> R.string.status_recording
                State.TRANSCRIBING -> R.string.status_transcribing
                State.ERROR -> R.string.status_error
            },
        )
    }

    private companion object {
        const val TAG = "MobWhispr"
        const val SAMPLE_RATE_HZ = 16_000
        const val CAPTURE_SECONDS = 3
        const val TARGET_SAMPLE_COUNT = SAMPLE_RATE_HZ * CAPTURE_SECONDS
        const val READ_BUFFER_SAMPLES = 2_048
        const val SPIKE_RESULT_TEXT = "ok"
    }
}
