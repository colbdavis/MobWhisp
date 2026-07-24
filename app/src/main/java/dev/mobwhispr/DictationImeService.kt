package dev.mobwhispr

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.TextView

/**
 * The MobWhispr keyboard: one button that records speech, uploads it for
 * transcription and commits the resulting text into the focused field.
 *
 * All state lives in a single [State] enum rendered by [render]. Every asynchronous
 * result carries the session number it was started with; any lifecycle event that
 * invalidates the keyboard cancels the recorder and the upload and bumps that
 * number, so stale callbacks can neither change the UI nor commit text.
 */
class DictationImeService : InputMethodService() {

    private enum class State {
        /** The API key or the microphone permission is missing. */
        NEEDS_SETUP,

        /** Ready; a tap starts recording. */
        IDLE,

        /** Recording; a tap stops and transcribes. */
        RECORDING,

        /** Uploading and awaiting text; taps are ignored. */
        TRANSCRIBING,

        /** Something failed; a tap re-checks the setup and returns to idle. */
        ERROR,
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val recorder = Recorder(mainHandler)

    private lateinit var prefs: Prefs

    /** Main-thread only. Incremented whenever pending work must be abandoned. */
    private var session = 0

    private var uploadClient: TranscriptionClient? = null
    private var micButton: Button? = null
    private var statusText: TextView? = null
    private var state = State.NEEDS_SETUP
    private var errorMessage = R.string.status_error_generic

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
    }

    @SuppressLint("InflateParams")
    override fun onCreateInputView(): View {
        val view = layoutInflater.inflate(R.layout.keyboard, null)
        val button = view.findViewById<Button>(R.id.mic_button)
        micButton = button
        statusText = view.findViewById(R.id.status_text)
        button.setOnClickListener { onMicClicked() }
        applyNavigationBarInsets(view)
        render(setupState())
        return view
    }

    /**
     * Keeps the keyboard controls above Android's transparent navigation bar. Newer
     * Android versions draw IME content edge-to-edge, otherwise the system collapse
     * and IME-picker buttons can overlap the Dictate button and status text.
     */
    @Suppress("DEPRECATION")
    private fun applyNavigationBarInsets(view: View) {
        val initialLeft = view.paddingLeft
        val initialTop = view.paddingTop
        val initialRight = view.paddingRight
        val initialBottom = view.paddingBottom
        view.setOnApplyWindowInsetsListener { target, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val navigation = insets.getInsets(WindowInsets.Type.navigationBars())
                target.setPadding(
                    initialLeft + navigation.left,
                    initialTop + navigation.top,
                    initialRight + navigation.right,
                    initialBottom + navigation.bottom,
                )
            } else {
                target.setPadding(
                    initialLeft + insets.systemWindowInsetLeft,
                    initialTop + insets.systemWindowInsetTop,
                    initialRight + insets.systemWindowInsetRight,
                    initialBottom + insets.systemWindowInsetBottom,
                )
            }
            insets
        }
        view.requestApplyInsets()
    }

    override fun onWindowShown() {
        super.onWindowShown()
        // A fresh window starts clean: pick up a key or permission granted meanwhile.
        if (state != State.RECORDING && state != State.TRANSCRIBING) render(setupState())
    }

    override fun onWindowHidden() {
        abandonWork()
        super.onWindowHidden()
    }

    override fun onFinishInput() {
        abandonWork()
        super.onFinishInput()
    }

    override fun onDestroy() {
        abandonWork()
        micButton = null
        statusText = null
        super.onDestroy()
    }

    /**
     * Cancels the recorder and the upload, then invalidates the session so results
     * already queued for the main thread are dropped. Cancellation always happens
     * before the owning reference is cleared.
     */
    private fun abandonWork() {
        recorder.cancel()
        uploadClient?.cancel()
        uploadClient = null
        session++
        if (state == State.RECORDING || state == State.TRANSCRIBING) render(setupState())
    }

    private fun onMicClicked() {
        when (state) {
            State.NEEDS_SETUP -> openSettings()
            State.IDLE -> startRecording()
            State.RECORDING -> stopRecording()
            State.TRANSCRIBING -> Unit
            State.ERROR -> {
                if (errorMessage == R.string.status_error_key) openSettings()
                else render(setupState())
            }
        }
    }

    private fun startRecording() {
        val ready = setupState()
        if (ready != State.IDLE) {
            render(ready)
            return
        }
        val current = ++session
        val started = recorder.start { result -> onRecorded(current, result) }
        if (!started) {
            fail(R.string.status_error_microphone)
            return
        }
        render(State.RECORDING)
    }

    private fun stopRecording() {
        if (state != State.RECORDING) return
        recorder.stop()
        // The worker still needs to finish the current read; show progress at once
        // and ignore further taps until the audio arrives.
        render(State.TRANSCRIBING)
    }

    private fun onRecorded(recordingSession: Int, result: Recorder.Result) {
        if (recordingSession != session) return
        when (result) {
            is Recorder.Result.Failed -> fail(
                when (result.failure) {
                    Recorder.Failure.MICROPHONE_UNAVAILABLE -> R.string.status_error_microphone
                    Recorder.Failure.CAPTURE_FAILED -> R.string.status_error_capture
                },
            )

            is Recorder.Result.Recorded -> {
                if (result.sampleCount == 0) {
                    fail(R.string.status_error_no_audio)
                    return
                }
                if (result.reachedCap) Log.i(TAG, "Recording stopped at the duration cap")
                render(State.TRANSCRIBING)
                upload(recordingSession, result.wav)
            }
        }
    }

    private fun upload(uploadSession: Int, wav: ByteArray) {
        val client = TranscriptionClient()
        uploadClient = client
        val baseUrl = prefs.baseUrl
        val apiKey = prefs.apiKey
        val language = prefs.language
        val prompt = prefs.prompt
        Thread({
            val result = client.transcribe(baseUrl, apiKey, wav, language, prompt)
            mainHandler.post {
                if (uploadSession != session || uploadClient !== client) return@post
                uploadClient = null
                // Defence in depth: only the state that started this upload commits.
                if (state != State.TRANSCRIBING) return@post
                onTranscribed(result)
            }
        }, UPLOAD_THREAD_NAME).start()
    }

    private fun onTranscribed(result: TranscriptionClient.Result) {
        when (result) {
            is TranscriptionClient.Result.Success -> commit(result.text)
            is TranscriptionClient.Result.Failed -> when (result.failure) {
                TranscriptionClient.Failure.CANCELLED -> render(setupState())
                TranscriptionClient.Failure.INVALID_KEY -> fail(R.string.status_error_key)
                TranscriptionClient.Failure.AUDIO_TOO_LARGE -> fail(R.string.status_error_too_long)
                TranscriptionClient.Failure.RATE_LIMITED -> fail(R.string.status_error_rate_limit)
                TranscriptionClient.Failure.SERVER_ERROR,
                TranscriptionClient.Failure.UNEXPECTED_RESPONSE,
                TranscriptionClient.Failure.NETWORK_ERROR,
                -> fail(R.string.status_error_network)
            }
        }
    }

    /** Commits the transcription exactly once, then returns the keyboard to idle. */
    private fun commit(rawText: String) {
        val text = sanitizeTranscript(rawText)
        if (text.isEmpty()) {
            fail(R.string.status_error_empty_result)
            return
        }
        val connection = currentInputConnection
        if (connection == null) {
            fail(R.string.status_error_no_target)
            return
        }
        val before = connection.getTextBeforeCursor(1, 0)
        val spaced = if (needsLeadingSpace(before, text)) " $text" else text
        // A dead connection reports the failure instead of throwing: without this the
        // keyboard would claim success while the text went nowhere.
        if (!connection.commitText(spaced, 1)) {
            fail(R.string.status_error_no_target)
            return
        }
        render(State.IDLE)
    }

    private fun fail(messageRes: Int) {
        errorMessage = messageRes
        render(State.ERROR)
    }

    private fun setupState(): State =
        if (prefs.hasApiKey && hasMicrophonePermission()) State.IDLE else State.NEEDS_SETUP

    private fun hasMicrophonePermission(): Boolean =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun openSettings() {
        startActivity(
            Intent(this, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    private fun render(newState: State) {
        state = newState
        val button = micButton ?: return
        // Stop must stay tappable while recording; the upload cannot be interrupted
        // by the mic button, so it is the only disabled state.
        button.isEnabled = newState != State.TRANSCRIBING
        button.setText(
            when (newState) {
                State.NEEDS_SETUP -> R.string.mic_setup
                State.IDLE -> R.string.mic_start
                State.RECORDING -> R.string.mic_stop
                State.TRANSCRIBING -> R.string.mic_working
                State.ERROR -> if (errorMessage == R.string.status_error_key) {
                    R.string.mic_setup
                } else {
                    R.string.mic_retry
                }
            },
        )
        statusText?.setText(
            when (newState) {
                State.NEEDS_SETUP -> setupMessage()
                State.IDLE -> R.string.status_ready
                State.RECORDING -> R.string.status_recording
                State.TRANSCRIBING -> R.string.status_transcribing
                State.ERROR -> errorMessage
            },
        )
    }

    private fun setupMessage(): Int =
        if (!prefs.hasApiKey) R.string.status_setup_key else R.string.status_setup_permission

    private companion object {
        const val TAG = "MobWhispr"
        const val UPLOAD_THREAD_NAME = "MobWhispr-upload"
    }
}

/**
 * Prepares the endpoint response for [android.view.inputmethod.InputConnection.commitText]:
 * carriage returns become newlines, because a bare CR is a control character that
 * editors render as a stray glyph instead of a line break, and the trailing newline
 * every transcription endpoint appends is dropped.
 */
internal fun sanitizeTranscript(rawText: String): String {
    val normalized = rawText.replace("\r\n", "\n").replace('\r', '\n')
    val trimmed = normalized.trimEnd('\n')
    return if (trimmed.isBlank()) "" else trimmed
}

/**
 * True when a single space must be inserted before the transcription: only when a
 * character precedes the cursor, that character is not whitespace, and the text
 * does not already start with whitespace.
 */
internal fun needsLeadingSpace(textBeforeCursor: CharSequence?, text: String): Boolean {
    if (textBeforeCursor.isNullOrEmpty()) return false
    if (textBeforeCursor[textBeforeCursor.length - 1].isWhitespace()) return false
    return text.isNotEmpty() && !text[0].isWhitespace()
}
