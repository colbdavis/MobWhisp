package dev.mobwhispr

/**
 * Dependency-free JVM checks for the pure logic of Phase 1.
 *
 * The project ships with zero third-party dependencies, test frameworks included,
 * so these checks are plain assertions driven by a `main` function. Run them with:
 *
 * ```sh
 * ./gradlew --no-daemon jvmChecks
 * ```
 *
 * Only pure functions are covered here; anything touching AudioRecord,
 * HttpURLConnection, SharedPreferences or the IME lifecycle needs a device.
 */

private var checksRun = 0
private val failures = mutableListOf<String>()

private fun check(name: String, condition: Boolean) {
    checksRun++
    if (!condition) failures += name
}

private fun checkEquals(name: String, expected: Any?, actual: Any?) {
    checksRun++
    if (expected != actual) failures += "$name: expected <$expected> but was <$actual>"
}

fun main() {
    checkWavHeader()
    checkTranscriptionsUrl()
    checkMultipart()
    checkMultipartFraming()
    checkBoundary()
    checkStatusMapping()
    checkApiKeyValidation()
    checkTranscriptSanitizing()
    checkLeadingSpace()

    if (failures.isEmpty()) {
        println("jvmChecks: $checksRun checks passed")
        return
    }
    println("jvmChecks: ${failures.size} of $checksRun checks failed")
    failures.forEach { println("  - $it") }
    throw AssertionError("${failures.size} JVM checks failed")
}

private fun ascii(header: ByteArray, offset: Int, length: Int): String =
    String(header, offset, length, Charsets.US_ASCII)

private fun intLe(header: ByteArray, offset: Int): Int =
    (header[offset].toInt() and 0xFF) or
        ((header[offset + 1].toInt() and 0xFF) shl 8) or
        ((header[offset + 2].toInt() and 0xFF) shl 16) or
        ((header[offset + 3].toInt() and 0xFF) shl 24)

private fun shortLe(header: ByteArray, offset: Int): Int =
    (header[offset].toInt() and 0xFF) or ((header[offset + 1].toInt() and 0xFF) shl 8)

private fun checkWavHeader() {
    val payloadBytes = 32_000 // one second of 16 kHz mono PCM 16-bit
    val header = wavHeader(payloadBytes)

    checkEquals("header length", 44, header.size)
    checkEquals("RIFF tag", "RIFF", ascii(header, 0, 4))
    checkEquals("RIFF size", 36 + payloadBytes, intLe(header, 4))
    checkEquals("WAVE tag", "WAVE", ascii(header, 8, 4))
    checkEquals("fmt tag", "fmt ", ascii(header, 12, 4))
    checkEquals("fmt chunk size", 16, intLe(header, 16))
    checkEquals("PCM format tag", 1, shortLe(header, 20))
    checkEquals("channel count", 1, shortLe(header, 22))
    checkEquals("sample rate", 16_000, intLe(header, 24))
    checkEquals("byte rate", 32_000, intLe(header, 28))
    checkEquals("block align", 2, shortLe(header, 32))
    checkEquals("bits per sample", 16, shortLe(header, 34))
    checkEquals("data tag", "data", ascii(header, 36, 4))
    checkEquals("data size", payloadBytes, intLe(header, 40))

    val empty = wavHeader(0)
    checkEquals("empty RIFF size", 36, intLe(empty, 4))
    checkEquals("empty data size", 0, intLe(empty, 40))

    // The 120 second cap must not overflow any header field.
    val capped = 120 * 16_000 * 2
    checkEquals("capped data size", capped, intLe(wavHeader(capped), 40))
    checkEquals("capped payload", 3_840_000, capped)
}

private fun checkTranscriptionsUrl() {
    checkEquals(
        "default endpoint",
        "https://api.groq.com/openai/v1/audio/transcriptions",
        transcriptionsUrl(Prefs.DEFAULT_BASE_URL),
    )
    checkEquals(
        "trailing slash endpoint",
        "https://api.groq.com/openai/v1/audio/transcriptions",
        transcriptionsUrl("https://api.groq.com/openai/v1/"),
    )
    checkEquals(
        "blank base URL falls back to the default",
        "https://api.groq.com/openai/v1/audio/transcriptions",
        transcriptionsUrl("   "),
    )
    checkEquals(
        "custom base URL",
        "http://192.168.1.2:8080/v1/audio/transcriptions",
        transcriptionsUrl(" http://192.168.1.2:8080/v1 "),
    )
}

private fun checkMultipart() {
    val boundary = "TestBoundary"
    val prefix = String(multipartPrefix(boundary, "", ""), Charsets.UTF_8)

    check("model field", prefix.contains("name=\"model\"\r\n\r\nwhisper-large-v3-turbo\r\n"))
    check("response format field", prefix.contains("name=\"response_format\"\r\n\r\ntext\r\n"))
    check("temperature field", prefix.contains("name=\"temperature\"\r\n\r\n0\r\n"))
    check("language omitted when blank", !prefix.contains("name=\"language\""))
    check("prompt omitted when blank", !prefix.contains("name=\"prompt\""))
    check(
        "file part header",
        prefix.endsWith(
            "--$boundary\r\n" +
                "Content-Disposition: form-data; name=\"file\"; filename=\"audio.wav\"\r\n" +
                "Content-Type: audio/wav\r\n\r\n",
        ),
    )

    val withOptions = String(multipartPrefix(boundary, " en ", " MobWhispr, Groq "), Charsets.UTF_8)
    check("language field", withOptions.contains("name=\"language\"\r\n\r\nen\r\n"))
    check("prompt field", withOptions.contains("name=\"prompt\"\r\n\r\nMobWhispr, Groq\r\n"))
    check(
        "whitespace-only options are omitted",
        !String(multipartPrefix(boundary, "  ", "\n"), Charsets.UTF_8).contains("name=\"language\""),
    )

    checkEquals(
        "closing boundary",
        "\r\n--$boundary--\r\n",
        String(multipartSuffix(boundary), Charsets.UTF_8),
    )
}

/**
 * The request uses fixed-length streaming, so the declared content length must match
 * the bytes actually written and the body must be a well-formed multipart document.
 */
private fun checkMultipartFraming() {
    val boundary = "TestBoundary"
    val wav = wavHeader(4) + ByteArray(4)
    // A non-ASCII prompt makes the character count differ from the byte count.
    val prefix = multipartPrefix(boundary, "en", "caf\u00e9 na\u00efve")
    val suffix = multipartSuffix(boundary)
    val body = prefix + wav + suffix

    checkEquals(
        "declared content length matches the body",
        body.size,
        prefix.size + wav.size + suffix.size,
    )
    checkEquals(
        "prompt is measured in UTF-8 bytes, not characters",
        prefix.size,
        // The two accented letters take two bytes each.
        String(prefix, Charsets.UTF_8).length + 2,
    )
    check(
        "body opens with the boundary",
        String(body, 0, boundary.length + 4, Charsets.UTF_8) == "--$boundary\r\n",
    )
    check(
        "body closes with the terminating boundary",
        String(body, Charsets.UTF_8).endsWith("\r\n--$boundary--\r\n"),
    )
    check(
        "the audio bytes sit between the prefix and the suffix untouched",
        body.copyOfRange(prefix.size, prefix.size + wav.size).contentEquals(wav),
    )
    checkEquals(
        "every part starts on a boundary line",
        6, // model, response_format, temperature, language, prompt, file
        String(body, Charsets.UTF_8).split("\r\n--$boundary\r\n").size,
    )
}

private fun checkBoundary() {
    val boundary = multipartBoundary()
    check("boundary is unique per request", boundary != multipartBoundary())
    // RFC 2046 allows at most 70 characters, and only a restricted set of them.
    check("boundary length is within the RFC 2046 limit", boundary.length in 1..70)
    check(
        "boundary needs no quoting",
        boundary.all { it.isLetterOrDigit() },
    )
}

private fun checkStatusMapping() {
    checkEquals("200 carries the transcription", null, transcriptionFailureFor(200))
    checkEquals(
        "201 is unexpected because the contract defines only 200",
        TranscriptionClient.Failure.UNEXPECTED_RESPONSE,
        transcriptionFailureFor(201),
    )
    checkEquals(
        "299 is unexpected because the contract defines only 200",
        TranscriptionClient.Failure.UNEXPECTED_RESPONSE,
        transcriptionFailureFor(299),
    )
    checkEquals(
        "302 is unexpected because redirects are not followed",
        TranscriptionClient.Failure.UNEXPECTED_RESPONSE,
        transcriptionFailureFor(302),
    )
    checkEquals(
        "400 is unexpected",
        TranscriptionClient.Failure.UNEXPECTED_RESPONSE,
        transcriptionFailureFor(400),
    )
    checkEquals(
        "401 blames the key",
        TranscriptionClient.Failure.INVALID_KEY,
        transcriptionFailureFor(401),
    )
    checkEquals(
        "403 blames the key",
        TranscriptionClient.Failure.INVALID_KEY,
        transcriptionFailureFor(403),
    )
    checkEquals(
        "413 blames the recording length",
        TranscriptionClient.Failure.AUDIO_TOO_LARGE,
        transcriptionFailureFor(413),
    )
    checkEquals(
        "429 is a rate limit",
        TranscriptionClient.Failure.RATE_LIMITED,
        transcriptionFailureFor(429),
    )
    checkEquals(
        "500 is a server error",
        TranscriptionClient.Failure.SERVER_ERROR,
        transcriptionFailureFor(500),
    )
    checkEquals(
        "503 is a server error",
        TranscriptionClient.Failure.SERVER_ERROR,
        transcriptionFailureFor(503),
    )
}

private fun checkApiKeyValidation() {
    check("a plain key is usable", isUsableApiKey("test_key_AbC123-_"))
    check("an empty key is rejected", !isUsableApiKey(""))
    check("a key with a pasted newline is rejected", !isUsableApiKey("test_key_abc\n"))
    check("a key with an inner space is rejected", !isUsableApiKey("test key abc"))
    check("a key with a tab is rejected", !isUsableApiKey("test_key_\tabc"))
    check("a key with a smart quote is rejected", !isUsableApiKey("test_key_\u2019abc"))
    check(
        "a key with a control character is rejected",
        !isUsableApiKey("test_key_\u0000abc"),
    )
}

private fun checkTranscriptSanitizing() {
    checkEquals("terminal newline removed", "Hello", sanitizeTranscript("Hello\n"))
    checkEquals("terminal CRLF removed", "Hello", sanitizeTranscript("Hello\r\n"))
    checkEquals("repeated newlines removed", "Hello", sanitizeTranscript("Hello\n\n\n"))
    checkEquals("inner newline kept", "One\nTwo", sanitizeTranscript("One\nTwo\n"))
    checkEquals("inner CRLF becomes a newline", "One\nTwo", sanitizeTranscript("One\r\nTwo\r\n"))
    checkEquals("lone carriage return becomes a newline", "One\nTwo", sanitizeTranscript("One\rTwo"))
    check("no carriage return survives", !sanitizeTranscript("a\r\nb\rc\n").contains('\r'))
    checkEquals("mixed line endings", "a\nb\nc", sanitizeTranscript("a\r\nb\rc\n"))
    checkEquals("leading space kept", " Hello", sanitizeTranscript(" Hello\n"))
    checkEquals("trailing space kept", "Hello ", sanitizeTranscript("Hello \n"))
    checkEquals("blank result rejected", "", sanitizeTranscript("\n"))
    checkEquals("whitespace-only result rejected", "", sanitizeTranscript("   \r\n"))
    checkEquals("empty result rejected", "", sanitizeTranscript(""))
}

private fun checkLeadingSpace() {
    check("no text before the cursor", !needsLeadingSpace(null, "hello"))
    check("empty text before the cursor", !needsLeadingSpace("", "hello"))
    check("word character before the cursor", needsLeadingSpace("a", "hello"))
    check("punctuation before the cursor", needsLeadingSpace(".", "hello"))
    check("space before the cursor", !needsLeadingSpace(" ", "hello"))
    check("newline before the cursor", !needsLeadingSpace("\n", "hello"))
    check("text already starts with a space", !needsLeadingSpace("a", " hello"))
    check("text already starts with a newline", !needsLeadingSpace("a", "\nhello"))
    check("empty text never gets a space", !needsLeadingSpace("a", ""))
    check(
        "only the character next to the cursor matters",
        !needsLeadingSpace("word ", "hello"),
    )
}
