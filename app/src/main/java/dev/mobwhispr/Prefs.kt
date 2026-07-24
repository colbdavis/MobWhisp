package dev.mobwhispr

import android.content.Context
import android.content.SharedPreferences

/**
 * Thin wrapper around the app-private [SharedPreferences] file that stores the
 * user supplied Groq credentials and transcription options.
 *
 * The values are kept in plaintext inside the app-private storage area, which is
 * the standard threat model for a non-rooted device. Nothing here is ever logged.
 */
class Prefs(context: Context) {

    private val preferences: SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    /**
     * The Groq API key. Reading returns the stored value or an empty string.
     * Writing trims the value; writing a blank value removes the key entirely.
     */
    var apiKey: String
        get() = preferences.getString(KEY_API_KEY, null).orEmpty().trim()
        set(value) {
            val normalized = value.trim()
            val editor = preferences.edit()
            if (normalized.isEmpty()) {
                editor.remove(KEY_API_KEY)
            } else {
                editor.putString(KEY_API_KEY, normalized)
            }
            editor.apply()
        }

    /** True when a non-blank API key has been saved. */
    val hasApiKey: Boolean
        get() = apiKey.isNotEmpty()

    /**
     * Base URL of the OpenAI-compatible endpoint. Not editable from the Phase 1
     * settings screen; the stored value is honoured so a later phase can expose it.
     */
    val baseUrl: String
        get() = preferences.getString(KEY_BASE_URL, null).orEmpty().trim().ifEmpty { DEFAULT_BASE_URL }

    /** Optional ISO language hint. Blank means auto-detect and the field is omitted. */
    val language: String
        get() = preferences.getString(KEY_LANGUAGE, null).orEmpty().trim()

    /** Optional vocabulary prompt. Blank means the field is omitted. */
    val prompt: String
        get() = preferences.getString(KEY_PROMPT, null).orEmpty().trim()

    companion object {
        const val DEFAULT_BASE_URL = "https://api.groq.com/openai/v1"

        private const val FILE_NAME = "mobwhispr"
        private const val KEY_API_KEY = "api_key"
        private const val KEY_BASE_URL = "base_url"
        private const val KEY_LANGUAGE = "language"
        private const val KEY_PROMPT = "prompt"
    }
}
