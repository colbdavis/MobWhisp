package dev.mobwhispr

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.ByteArrayOutputStream

/**
 * Captures 16 kHz mono PCM 16-bit audio into RAM on a dedicated worker thread and
 * hands back a complete WAV file.
 *
 * Threading contract: [start], [stop] and [cancel] are main-thread only. The
 * worker thread exclusively owns the [AudioRecord] instance, which means
 * it is the only thread that stops and releases it. Cross-thread coordination is
 * limited to two volatile flags, so no cancellation path can race with `release()`.
 *
 * Exactly one terminal [Result] is delivered per successful [start], on the main
 * thread, unless [cancel] discards it first.
 */
class Recorder(private val mainHandler: Handler = Handler(Looper.getMainLooper())) {

    /** Why a recording could not produce audio. */
    enum class Failure {
        /** The microphone could not be opened (busy, denied or unsupported). */
        MICROPHONE_UNAVAILABLE,

        /** The microphone opened but reading the stream failed part way through. */
        CAPTURE_FAILED,
    }

    /** Terminal outcome of a recording. */
    sealed class Result {
        /**
         * @param wav complete WAV file: 44-byte header followed by the PCM payload.
         * @param sampleCount number of 16-bit samples captured (0 when nothing arrived).
         * @param reachedCap true when recording stopped because the duration cap was hit.
         */
        class Recorded(
            val wav: ByteArray,
            val sampleCount: Int,
            val reachedCap: Boolean,
        ) : Result()

        class Failed(val failure: Failure) : Result()
    }

    // Main-thread state.
    private var listener: ((Result) -> Unit)? = null
    private var worker: Thread? = null
    private var running = false

    // Worker coordination.
    @Volatile
    private var generation = 0

    @Volatile
    private var stopRequested = false

    /**
     * Starts a recording. Returns false when a recording is already in flight or the
     * previous worker has not released the microphone yet, in which case [onResult]
     * is never invoked.
     */
    fun start(onResult: (Result) -> Unit): Boolean {
        if (running) return false
        // A cancelled worker still owns an AudioRecord for at most one read chunk.
        // Wait for it so that only one recorder is ever open; if it somehow outlives
        // the timeout, refuse to start rather than opening a second microphone.
        if (!joinWorker()) return false
        val session = ++generation
        stopRequested = false
        running = true
        listener = onResult
        val thread = Thread({ record(session) }, THREAD_NAME)
        worker = thread
        thread.start()
        return true
    }

    /**
     * Requests a normal stop. Idempotent: repeated taps are ignored and the pending
     * result is still delivered.
     */
    fun stop() {
        if (!running) return
        stopRequested = true
    }

    /**
     * Cancels the recording and discards its result. Idempotent and safe to call
     * from any lifecycle callback, including when nothing is recording.
     */
    fun cancel() {
        generation++
        stopRequested = true
        running = false
        listener = null
    }

    /**
     * Waits for a previous worker to let go of its [AudioRecord]. Returns false when
     * it is still alive after the timeout, in which case the reference is kept so the
     * next attempt waits for the same thread instead of forgetting about it.
     */
    private fun joinWorker(): Boolean {
        val previous = worker ?: return true
        if (previous.isAlive) {
            try {
                previous.join(WORKER_JOIN_TIMEOUT_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        if (previous.isAlive) {
            Log.w(TAG, "Previous recorder thread is still running")
            return false
        }
        worker = null
        return true
    }

    /**
     * Worker body. Owns the [AudioRecord] for its whole lifetime, including release.
     *
     * The RECORD_AUDIO permission is verified by the caller before [start]; an IME
     * cannot request it itself.
     */
    private fun record(session: Int) {
        // The worker must always deliver: a callback lost to an unexpected throwable
        // would strand the keyboard waiting for audio that never arrives.
        val result = try {
            capture(session)
        } catch (error: Throwable) {
            Log.e(TAG, "Unexpected recorder failure", error)
            Result.Failed(Failure.CAPTURE_FAILED)
        }
        deliver(session, result)
    }

    @SuppressLint("MissingPermission")
    private fun capture(session: Int): Result {
        var recorder: AudioRecord? = null
        var capturing = false
        val buffer = ByteArrayOutputStream(INITIAL_BUFFER_BYTES)
        try {
            // Reserve the header bytes up front so the payload is never copied twice.
            buffer.write(ByteArray(WAV_HEADER_BYTES))

            val minimumBufferBytes = AudioRecord.getMinBufferSize(
                SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minimumBufferBytes <= 0) {
                throw IllegalStateException("Invalid minimum buffer size: $minimumBufferBytes")
            }
            val opened = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE_HZ)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(
                    maxOf(minimumBufferBytes * 2, READ_BUFFER_SAMPLES * BYTES_PER_SAMPLE * 4),
                )
                .build()
            recorder = opened
            if (opened.state != AudioRecord.STATE_INITIALIZED) {
                throw IllegalStateException("AudioRecord did not initialize")
            }
            opened.startRecording()
            if (opened.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IllegalStateException("AudioRecord did not start")
            }
            capturing = true

            val samples = ShortArray(READ_BUFFER_SAMPLES)
            val encoded = ByteArray(READ_BUFFER_SAMPLES * BYTES_PER_SAMPLE)
            var payloadBytes = 0
            var reachedCap = false
            val deadlineMillis = SystemClock.elapsedRealtime() + MAX_DURATION_MILLIS
            while (session == generation && !stopRequested) {
                val remainingSamples = (MAX_PAYLOAD_BYTES - payloadBytes) / BYTES_PER_SAMPLE
                if (remainingSamples <= 0 || SystemClock.elapsedRealtime() >= deadlineMillis) {
                    reachedCap = true
                    break
                }
                val count = opened.read(
                    samples,
                    0,
                    minOf(samples.size, remainingSamples),
                    AudioRecord.READ_BLOCKING,
                )
                if (count < 0) throw IllegalStateException("AudioRecord read failed: $count")
                if (count == 0) {
                    Thread.sleep(ZERO_READ_DELAY_MS)
                    continue
                }
                var offset = 0
                for (index in 0 until count) {
                    val sample = samples[index].toInt()
                    encoded[offset++] = (sample and 0xFF).toByte()
                    encoded[offset++] = ((sample shr 8) and 0xFF).toByte()
                }
                buffer.write(encoded, 0, offset)
                payloadBytes += offset
            }

            if (session != generation) {
                // Cancelled: the result is dropped anyway, so skip copying up to 3.8 MB.
                return Result.Failed(Failure.CAPTURE_FAILED)
            }
            val wav = buffer.toByteArray()
            System.arraycopy(wavHeader(payloadBytes), 0, wav, 0, WAV_HEADER_BYTES)
            return Result.Recorded(wav, payloadBytes / BYTES_PER_SAMPLE, reachedCap)
        } catch (error: Exception) {
            Log.e(TAG, "Audio capture failed", error)
            return Result.Failed(failureFor(capturing))
        } catch (error: OutOfMemoryError) {
            Log.e(TAG, "Ran out of memory while recording", error)
            return Result.Failed(failureFor(capturing))
        } finally {
            releaseQuietly(recorder, capturing)
        }
    }

    private fun failureFor(capturing: Boolean): Failure =
        if (capturing) Failure.CAPTURE_FAILED else Failure.MICROPHONE_UNAVAILABLE

    private fun releaseQuietly(recorder: AudioRecord?, capturing: Boolean) {
        if (recorder == null) return
        if (capturing) {
            try {
                recorder.stop()
            } catch (error: IllegalStateException) {
                Log.w(TAG, "AudioRecord was already stopped", error)
            }
        }
        recorder.release()
    }

    private fun deliver(session: Int, result: Result) {
        mainHandler.post {
            if (session != generation) return@post
            val callback = listener ?: return@post
            listener = null
            worker = null
            running = false
            callback(result)
        }
    }

    companion object {
        const val SAMPLE_RATE_HZ = 16_000
        const val MAX_DURATION_SECONDS = 120

        private const val TAG = "MobWhispr"
        private const val THREAD_NAME = "MobWhispr-recorder"
        private const val WORKER_JOIN_TIMEOUT_MS = 500L
        private const val ZERO_READ_DELAY_MS = 10L
        private const val MAX_DURATION_MILLIS = MAX_DURATION_SECONDS * 1_000L
        private const val READ_BUFFER_SAMPLES = 1_600 // 100 ms, bounding cancellation latency.
        private const val INITIAL_BUFFER_BYTES = 512 * 1_024
        private const val MAX_PAYLOAD_BYTES =
            MAX_DURATION_SECONDS * SAMPLE_RATE_HZ * CHANNEL_COUNT * BYTES_PER_SAMPLE
    }
}

private const val WAV_HEADER_BYTES = 44
private const val BYTES_PER_SAMPLE = 2
private const val BITS_PER_SAMPLE = 16
private const val CHANNEL_COUNT = 1
private const val PCM_FORMAT_TAG = 1

/**
 * Builds the canonical 44-byte little-endian WAV header for the mono PCM 16-bit
 * payload produced by [Recorder].
 */
internal fun wavHeader(
    payloadBytes: Int,
    sampleRateHz: Int = Recorder.SAMPLE_RATE_HZ,
    channelCount: Int = CHANNEL_COUNT,
): ByteArray {
    val header = ByteArray(WAV_HEADER_BYTES)
    val blockAlign = channelCount * BYTES_PER_SAMPLE
    writeAscii(header, 0, "RIFF")
    writeIntLe(header, 4, WAV_HEADER_BYTES - 8 + payloadBytes)
    writeAscii(header, 8, "WAVE")
    writeAscii(header, 12, "fmt ")
    writeIntLe(header, 16, 16) // PCM fmt chunk size
    writeShortLe(header, 20, PCM_FORMAT_TAG)
    writeShortLe(header, 22, channelCount)
    writeIntLe(header, 24, sampleRateHz)
    writeIntLe(header, 28, sampleRateHz * blockAlign)
    writeShortLe(header, 32, blockAlign)
    writeShortLe(header, 34, BITS_PER_SAMPLE)
    writeAscii(header, 36, "data")
    writeIntLe(header, 40, payloadBytes)
    return header
}

private fun writeAscii(target: ByteArray, offset: Int, text: String) {
    for (index in text.indices) {
        target[offset + index] = text[index].code.toByte()
    }
}

private fun writeIntLe(target: ByteArray, offset: Int, value: Int) {
    target[offset] = (value and 0xFF).toByte()
    target[offset + 1] = ((value shr 8) and 0xFF).toByte()
    target[offset + 2] = ((value shr 16) and 0xFF).toByte()
    target[offset + 3] = ((value shr 24) and 0xFF).toByte()
}

private fun writeShortLe(target: ByteArray, offset: Int, value: Int) {
    target[offset] = (value and 0xFF).toByte()
    target[offset + 1] = ((value shr 8) and 0xFF).toByte()
}
