# MobWhispr

MobWhispr is a small Android input method editor (IME) for dictating into the focused field of any app. It records speech locally, sends it to an OpenAI-compatible transcription endpoint, and inserts the returned text.

This repository contains the **Phase 1 MVP** from [PLAN.md](PLAN.md). It is not a full keyboard or a release-ready distribution.

## Phase 1: what works

- A one-button IME: tap **Dictate** to start and **Stop** to finish.
- 16 kHz, mono, 16-bit PCM recording, wrapped as WAV in memory. Recording stops at 120 seconds (about 3.84 MB of PCM payload).
- Multipart upload and plain-text transcription through the configured OpenAI-compatible endpoint.
- Result insertion into the current `InputConnection`.
- Simple smart spacing: a leading space is inserted only when the character immediately before the cursor is non-whitespace and the transcription does not already start with whitespace.
- Setup screen for a user-provided Groq API key, microphone permission, and the Android keyboard-settings shortcut.
- Clear setup, microphone, empty-result, key, rate-limit, upload-size, and network error states.
- Automatic light and dark themes following the Android system setting.

The only user-editable Phase 1 option is the API key. Language, vocabulary prompt, and base-URL settings are not exposed in the UI yet; their stored values default to blank/automatic language and the default endpoint below.

## Requirements

- Android 8.0 / API 26 or later (`minSdk 26`; `targetSdk 36`).
- JDK 17.
- Android SDK Platform 36 and Build Tools 36.0.0.
- Android Platform-Tools (`adb`) to install and debug on a device.
- Network access and your own Groq API key for the default service.

The Gradle wrapper downloads Gradle 8.13 on first use. The app uses no third-party runtime dependencies.

## Build

From the repository root:

```sh
# Debug APK
./gradlew --no-daemon assembleDebug

# Optimized, unsigned release APK
./gradlew --no-daemon assembleRelease
```

Outputs:

- Debug: `app/build/outputs/apk/debug/app-debug.apk`
- Release: `app/build/outputs/apk/release/app-release-unsigned.apk`

The release build enables R8 and resource shrinking, but this project has **no signing configuration**. `app-release-unsigned.apk` is not a signed release artifact.

## Install and set up

1. Build the debug APK and connect an authorized device:

   ```sh
   adb devices
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```

2. Open **MobWhispr**.
3. Paste **your own** Groq API key and tap **Save API key**.
4. Tap **Grant microphone permission** and allow it in Android.
5. Tap **Enable MobWhispr keyboard**, enable it in Android’s keyboard settings, then open any editable field and switch to MobWhispr using the system IME picker/globe control.

Android may warn when enabling a third-party keyboard. Review that warning before enabling it.

## Use

1. With MobWhispr active in a text field, tap **Dictate** and speak.
2. Tap **Stop**. The button changes to **Working…** while the WAV is uploaded and transcribed.
3. The returned non-empty text is inserted into the field. A trailing line ending is removed; internal line endings are preserved.

The IME checks only the character immediately before the cursor to decide whether to add a leading space. If the focused field disappears before the response arrives, the transcription is not inserted. Closing or hiding the IME cancels recording/upload work and drops its result.

## Transcription endpoint and API contract

The default base URL is:

```text
https://api.groq.com/openai/v1
```

The default model is `whisper-large-v3-turbo`. The client posts to:

```text
POST {baseUrl}/audio/transcriptions
Authorization: Bearer <your API key>
Content-Type: multipart/form-data
Accept: text/plain
```

Multipart fields are:

| Field | Value |
| --- | --- |
| `file` | `audio.wav`, `audio/wav` |
| `model` | `whisper-large-v3-turbo` |
| `response_format` | `text` |
| `temperature` | `0` |
| `language` | optional; omitted when blank |
| `prompt` | optional; omitted when blank |

Only HTTP 200 is treated as a completed plain-text transcription. The connection timeout is 10 seconds and the read timeout is 60 seconds. Redirects are not followed and requests are not retried. HTTP 401/403 is shown as an invalid key; 413 as a recording-too-long error; 429 as rate limiting; and server, timeout, and other transport failures as a network error.

The base URL is read from private preferences and defaults to the Groq URL above. Phase 1 has no screen to change it, language, or prompt, so using another compatible endpoint is not a supported user-facing configuration path yet.

## Privacy and security

- You supply the API key; none is bundled in the app or repository.
- The key is stored in plaintext in app-private `SharedPreferences`. It is not encrypted. This is a deliberate size trade-off and should be considered when choosing where to use the app.
- The settings window uses `FLAG_SECURE`, which prevents Android screenshots and the recents thumbnail for that window.
- Audio is held in RAM only while recording/uploading. MobWhispr does not create an audio file, transcription history, or recording archive. App backup and device-transfer backup are disabled.
- When you dictate, the WAV audio, authorization header, and request fields are uploaded to the configured endpoint. The endpoint operator’s privacy policy and security controls apply there.
- The app does not log API keys, audio bytes, or response text. It may log status codes and exception types for debugging.

As an IME, Android grants MobWhispr access to the active input connection. The current code reads at most one preceding character for spacing and commits the transcription; it does not maintain a text history.

## Troubleshooting

### ADB or installation

```sh
adb devices
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

If no device is listed, enable Developer options and USB debugging, approve the computer’s RSA prompt, and reconnect the device. If an existing installation has a different signing certificate, remove it only if losing its local settings is acceptable:

```sh
adb uninstall dev.mobwhispr
```

Then install the debug APK again.

### Setup, key, or network failures

- **Set up** on the IME: return to the MobWhispr app, save a non-empty key, grant microphone permission, and enable/switch to the IME.
- **Invalid API key**: save the key again without spaces or pasted line breaks. Confirm that it is active with the service provider; never share it in an issue, chat, or command history.
- **Network error**: check the device connection and that the configured endpoint is reachable and supports the contract above. The app does not retry because it discards the audio after the request ends.
- **Microphone unavailable/no audio**: check Android’s microphone permission and ensure another app is not using the microphone.

### Safe Logcat

MobWhispr uses the `MobWhispr` tag. This command shows its logs without putting credentials on the command line:

```sh
adb logcat -c
adb logcat -v time MobWhispr:V '*:S'
```

Do not add authorization headers, API keys, recordings, or transcription text to logs or bug reports.

## Verification

Run the dependency-free JVM checks, Android lint, and builds:

```sh
./gradlew --no-daemon jvmChecks lintDebug assembleDebug assembleRelease
```

`jvmChecks` covers WAV-header construction, multipart framing, endpoint construction, HTTP status mapping, key validation, transcript cleanup, and leading-space behavior. `lintDebug` writes its report under `app/build/reports/`.

Check the Phase 3 target budget (less than 10 MiB) against the unsigned release APK:

```sh
apk=app/build/outputs/apk/release/app-release-unsigned.apk
stat -c '%n: %s bytes' "$apk"
test "$(stat -c%s "$apk")" -lt $((10 * 1024 * 1024)) && echo 'APK is below 10 MiB'
```

Device testing is still required for `AudioRecord`, microphone permission behavior from an active IME, network upload, and insertion into third-party apps.

## Project structure

The five production Kotlin files are:

```text
app/src/main/java/dev/mobwhispr/
├── DictationImeService.kt    IME UI, state machine, lifecycle, and text insertion
├── Recorder.kt               AudioRecord capture and in-memory WAV creation
├── TranscriptionClient.kt    Multipart HttpURLConnection transcription client
├── Prefs.kt                  App-private preferences and defaults
└── SettingsActivity.kt       API-key, permission, and IME-enable setup screen
```

Layouts and IME metadata are in `app/src/main/res/`; Gradle configuration is in `app/build.gradle.kts` and the root build files.

## Phase 0 evidence

The feasibility spike verified microphone capture from the active IME on a Pixel 6a: over three seconds it captured exactly **48,000 samples**, with **46,552 non-zero** samples and a peak of **13,332**. The Android version for that test was not recorded.

## Not included yet

The following planned work is absent from this Phase 1 MVP:

- Backspace, space, enter, globe/switch-IME keys, recording cancel, VU meter, recording/transcription timers, and push-to-talk mode.
- Settings UI for language, vocabulary prompt, and base URL.
- Local Whisper, streaming/partial results, VAD/silence auto-stop, transcription history, spoken punctuation commands, and themes.
- Release packaging work such as measured release distribution, signing, release hosting, F-Droid metadata/submission, and a license file.

## License

[PLAN.md](PLAN.md) targets GPL-3.0, but this repository does not yet contain a `LICENSE` file. Release licensing is pending; do not treat the project as GPL-3.0-licensed until a license is added.
