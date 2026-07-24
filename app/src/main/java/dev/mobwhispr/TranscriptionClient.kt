package dev.mobwhispr

import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * Uploads a WAV recording to an OpenAI-compatible `audio/transcriptions` endpoint
 * with a hand-rolled `multipart/form-data` body over [HttpURLConnection].
 *
 * [transcribe] is synchronous and must be called from a background thread. Each
 * instance serves a single request: [cancel] may be called from any thread and
 * aborts the in-flight request by disconnecting the connection.
 *
 * Neither the API key, the audio, nor any response body is ever logged.
 */
class TranscriptionClient {

    /** Why a transcription request did not produce text. */
    enum class Failure {
        /** 401/403: the API key is missing, wrong or revoked. */
        INVALID_KEY,

        /** 413: the recording exceeds the endpoint upload limit. */
        AUDIO_TOO_LARGE,

        /** 429: rate limited. */
        RATE_LIMITED,

        /** 5xx: the endpoint failed. */
        SERVER_ERROR,

        /** Connection refused, DNS failure, TLS failure or timeout. */
        NETWORK_ERROR,

        /** Any other HTTP status. */
        UNEXPECTED_RESPONSE,

        /** [cancel] was called; the caller must not surface this as an error. */
        CANCELLED,
    }

    /** Terminal outcome of a transcription request. */
    sealed class Result {
        class Success(val text: String) : Result()

        class Failed(val failure: Failure) : Result()
    }

    @Volatile
    private var cancelled = false

    @Volatile
    private var connection: HttpURLConnection? = null

    /**
     * Posts [wav] and returns the transcription text. Blocks until the endpoint
     * answers, the timeouts elapse or [cancel] is called. There is no retry: the
     * audio is released as soon as this returns.
     *
     * @param language optional ISO language hint; omitted from the request when blank.
     * @param prompt optional vocabulary hint; omitted from the request when blank.
     */
    fun transcribe(
        baseUrl: String,
        apiKey: String,
        wav: ByteArray,
        language: String = "",
        prompt: String = "",
    ): Result {
        if (cancelled) return Result.Failed(Failure.CANCELLED)
        // A key carrying whitespace or non-ASCII characters cannot go into a header:
        // reject it here so the user is told to fix the key instead of the network.
        if (!isUsableApiKey(apiKey)) return Result.Failed(Failure.INVALID_KEY)

        val endpoint = try {
            URL(transcriptionsUrl(baseUrl))
        } catch (error: IOException) {
            Log.w(TAG, "Invalid endpoint URL: ${error.javaClass.simpleName}")
            return Result.Failed(Failure.NETWORK_ERROR)
        }

        val boundary = multipartBoundary()
        val prefix = multipartPrefix(boundary, language, prompt)
        val suffix = multipartSuffix(boundary)

        var http: HttpURLConnection? = null
        try {
            http = endpoint.openConnection() as HttpURLConnection
            connection = http
            if (cancelled) return Result.Failed(Failure.CANCELLED)

            http.requestMethod = "POST"
            http.doOutput = true
            http.useCaches = false
            http.instanceFollowRedirects = false
            http.connectTimeout = CONNECT_TIMEOUT_MS
            http.readTimeout = READ_TIMEOUT_MS
            http.setRequestProperty("Authorization", "Bearer $apiKey")
            http.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            http.setRequestProperty("Accept", "text/plain")
            http.setFixedLengthStreamingMode(
                prefix.size.toLong() + wav.size.toLong() + suffix.size.toLong(),
            )

            http.outputStream.use { output ->
                output.write(prefix)
                writePayload(output, wav)
                output.write(suffix)
                output.flush()
            }

            val status = http.responseCode
            val failure = transcriptionFailureFor(status)
                ?: return Result.Success(readBounded(http.inputStream))
            // Read and discard so the connection can be reused; never logged.
            discardBounded(http.errorStream)
            Log.w(TAG, "Transcription endpoint returned HTTP $status")
            return Result.Failed(failure)
        } catch (error: IOException) {
            return abortResult(error)
        } catch (error: RuntimeException) {
            // A disconnect from cancel() can surface as an unchecked exception.
            return abortResult(error)
        } finally {
            connection = null
            http?.disconnect()
        }
    }

    /** Aborts the in-flight request. Idempotent and safe from any thread. */
    fun cancel() {
        cancelled = true
        val open = connection
        connection = null
        if (open == null) return
        try {
            open.disconnect()
        } catch (error: RuntimeException) {
            Log.w(TAG, "Disconnect failed: ${error.javaClass.simpleName}")
        }
    }

    private fun abortResult(error: Throwable): Result {
        if (cancelled) return Result.Failed(Failure.CANCELLED)
        // Only the exception type is logged: messages can echo request content.
        Log.w(TAG, "Transcription request failed: ${error.javaClass.simpleName}")
        return Result.Failed(Failure.NETWORK_ERROR)
    }

    private fun writePayload(output: OutputStream, wav: ByteArray) {
        var offset = 0
        while (offset < wav.size) {
            if (cancelled) throw IOException("Upload cancelled")
            val length = minOf(UPLOAD_CHUNK_BYTES, wav.size - offset)
            output.write(wav, offset, length)
            offset += length
        }
    }

    private fun readBounded(stream: InputStream?): String {
        if (stream == null) return ""
        val collected = ByteArrayOutputStream()
        stream.use { input ->
            val chunk = ByteArray(READ_CHUNK_BYTES)
            while (collected.size() < MAX_RESPONSE_BYTES) {
                val count = input.read(chunk, 0, minOf(chunk.size, MAX_RESPONSE_BYTES - collected.size()))
                if (count <= 0) break
                collected.write(chunk, 0, count)
            }
        }
        return collected.toString(Charsets.UTF_8.name())
    }

    private fun discardBounded(stream: InputStream?) {
        if (stream == null) return
        try {
            stream.use { input ->
                val chunk = ByteArray(READ_CHUNK_BYTES)
                var total = 0
                while (total < MAX_ERROR_BYTES) {
                    val count = input.read(chunk)
                    if (count <= 0) break
                    total += count
                }
            }
        } catch (error: IOException) {
            Log.w(TAG, "Could not drain the error stream: ${error.javaClass.simpleName}")
        }
    }

    companion object {
        const val MODEL = "whisper-large-v3-turbo"
        const val RESPONSE_FORMAT = "text"
        const val TEMPERATURE = "0"
        const val FILE_NAME = "audio.wav"
        const val FILE_CONTENT_TYPE = "audio/wav"

        private const val TAG = "MobWhispr"
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val READ_TIMEOUT_MS = 60_000
        private const val UPLOAD_CHUNK_BYTES = 64 * 1_024
        private const val READ_CHUNK_BYTES = 8 * 1_024

        // Two minutes of speech is a few kilobytes of text; the bound only exists so a
        // misbehaving endpoint cannot push an unbounded string into a foreign editor.
        private const val MAX_RESPONSE_BYTES = 64 * 1_024
        private const val MAX_ERROR_BYTES = 8 * 1_024
    }
}

/**
 * Maps an HTTP status to the failure to surface, or null when the response carries
 * the transcription. The API contract defines only HTTP 200 as a completed plain-text
 * transcription; asynchronous or otherwise unexpected 2xx responses are rejected.
 *
 * Redirects are deliberately not followed (the Authorization header must not reach
 * another host and a fixed-length body cannot be replayed), so 3xx is unexpected.
 */
internal fun transcriptionFailureFor(status: Int): TranscriptionClient.Failure? = when {
    status == HTTP_OK -> null
    status == HTTP_UNAUTHORIZED || status == HTTP_FORBIDDEN ->
        TranscriptionClient.Failure.INVALID_KEY

    status == HTTP_PAYLOAD_TOO_LARGE -> TranscriptionClient.Failure.AUDIO_TOO_LARGE
    status == HTTP_TOO_MANY_REQUESTS -> TranscriptionClient.Failure.RATE_LIMITED
    status >= HTTP_SERVER_ERROR -> TranscriptionClient.Failure.SERVER_ERROR
    else -> TranscriptionClient.Failure.UNEXPECTED_RESPONSE
}

/**
 * True when [apiKey] can be sent verbatim in an `Authorization` header. Anything
 * outside printable ASCII (a stray newline from a paste, a smart quote) would make
 * the HTTP stack throw, which would otherwise be reported as a network error.
 */
internal fun isUsableApiKey(apiKey: String): Boolean =
    apiKey.isNotEmpty() && apiKey.all { it.code in PRINTABLE_ASCII_FIRST..PRINTABLE_ASCII_LAST }

/**
 * Builds a multipart boundary: a fixed prefix plus 32 hex digits, so it is unique,
 * free of characters needing quoting, and well inside the 70 character RFC 2046 limit.
 */
internal fun multipartBoundary(): String =
    BOUNDARY_PREFIX + UUID.randomUUID().toString().replace("-", "")

private const val BOUNDARY_PREFIX = "MobWhisprBoundary"
private const val PRINTABLE_ASCII_FIRST = 0x21
private const val PRINTABLE_ASCII_LAST = 0x7E
private const val HTTP_OK = 200
private const val HTTP_UNAUTHORIZED = 401
private const val HTTP_FORBIDDEN = 403
private const val HTTP_PAYLOAD_TOO_LARGE = 413
private const val HTTP_TOO_MANY_REQUESTS = 429
private const val HTTP_SERVER_ERROR = 500

/** Joins [baseUrl] with the transcriptions path, tolerating a trailing slash. */
internal fun transcriptionsUrl(baseUrl: String): String {
    val trimmed = baseUrl.trim().ifEmpty { Prefs.DEFAULT_BASE_URL }.trimEnd('/')
    return "$trimmed/audio/transcriptions"
}

/**
 * Builds everything that precedes the audio bytes: the text fields followed by the
 * header of the file part. Optional fields are omitted when blank.
 */
internal fun multipartPrefix(boundary: String, language: String, prompt: String): ByteArray {
    val body = StringBuilder()
    appendField(body, boundary, "model", TranscriptionClient.MODEL)
    appendField(body, boundary, "response_format", TranscriptionClient.RESPONSE_FORMAT)
    appendField(body, boundary, "temperature", TranscriptionClient.TEMPERATURE)
    if (language.isNotBlank()) appendField(body, boundary, "language", language.trim())
    if (prompt.isNotBlank()) appendField(body, boundary, "prompt", prompt.trim())
    body.append("--").append(boundary).append(CRLF)
        .append("Content-Disposition: form-data; name=\"file\"; filename=\"")
        .append(TranscriptionClient.FILE_NAME).append('"').append(CRLF)
        .append("Content-Type: ").append(TranscriptionClient.FILE_CONTENT_TYPE).append(CRLF)
        .append(CRLF)
    return body.toString().toByteArray(Charsets.UTF_8)
}

/** Builds the bytes that close the file part and the body. */
internal fun multipartSuffix(boundary: String): ByteArray =
    (CRLF + "--" + boundary + "--" + CRLF).toByteArray(Charsets.UTF_8)

private const val CRLF = "\r\n"

private fun appendField(target: StringBuilder, boundary: String, name: String, value: String) {
    target.append("--").append(boundary).append(CRLF)
        .append("Content-Disposition: form-data; name=\"").append(name).append('"').append(CRLF)
        .append(CRLF)
        .append(value).append(CRLF)
}
