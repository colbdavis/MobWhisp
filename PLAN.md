# MobWhispr — Development Plan

FOSS Android app, KISS philosophy: a keyboard (IME) with a single button that
dictates text into any app, transcribing via `whisper-large-v3-turbo` on Groq.

**Constraints:** APK < 10 MB (realistic target ~1 MB), zero third-party
dependencies, no API key in the repo (the user supplies their own).

---

## 1. Architecture

### Components (5 source files, ~700 lines total)

```
app/src/main/java/dev/mobwhispr/
  DictationImeService.kt   InputMethodService: keyboard UI + state machine
  Recorder.kt              AudioRecord → PCM in RAM → WAV byte[]
  TranscriptionClient.kt   multipart POST over HttpURLConnection
  Prefs.kt                 SharedPreferences wrapper
  SettingsActivity.kt      API key, language, prompt, base URL, mic permission

app/src/main/res/
  xml/method.xml           IME declaration
  layout/keyboard.xml      LinearLayout: mic, backspace, space, enter, globe
  layout/settings.xml      form
```

### Data flow

```
AudioRecord(16 kHz, mono, PCM 16-bit)
   → ByteArrayOutputStream in RAM (cap 120 s ≈ 3.8 MB, never touches disk)
   → prepend 44-byte WAV header
   → POST multipart/form-data
   → text → InputConnection.commitText(text, 1)
```

### State machine

```
NEEDS_SETUP ──(key + permission ok)──▶ IDLE
IDLE ──(tap mic)──▶ RECORDING ──(tap stop / 120s cap)──▶ TRANSCRIBING
TRANSCRIBING ──(200)──▶ commitText ──▶ IDLE
TRANSCRIBING ──(error)──▶ ERROR ──(tap)──▶ IDLE
```

One `enum class State`, one `render(state)` function. No other shared state, no
ViewModel, no observables.

---

## 2. Technical choices and rationale

### Why an IME and nothing else
- `InputMethodService` is the only surface that inserts text into **any** app
  through `InputConnection`, with no invasive permissions.
- `RecognitionService` (the `SpeechRecognizer` API) only works if the target app
  explicitly invokes it → partial coverage.
- `AccessibilityService` is invasive and requires justification on the stores.
- Floating overlay + clipboard: fragile, requires `SYSTEM_ALERT_WINDOW`.

The user **keeps their usual keyboard** and switches to MobWhispr to dictate
(globe key → `InputMethodManager.showInputMethodPicker()`).

### APK budget — what NOT to use

| Excluded | Cost avoided | Replacement |
|---|---|---|
| Jetpack Compose | ~3 MB | Views + XML |
| AppCompat + Material | ~2 MB | `android.app.Activity`, platform theme |
| OkHttp / Retrofit / Moshi | ~1 MB | `HttpURLConnection` + `response_format=text` |
| kotlinx-coroutines | ~300 KB post-R8 | `Thread` + `Handler(Looper.getMainLooper())` |
| EncryptedSharedPreferences (Tink) | ~1 MB | private `SharedPreferences` |

With Kotlin stdlib + R8 full mode + `shrinkResources`: estimated
**~800 KB – 1.5 MB**. (Verify at the end of Phase 3; if it ever needs to go
lower, rewriting in Java drops the Kotlin stdlib — but it shouldn't come to that.)

### Audio format
`AudioRecord` at 16 kHz mono PCM 16-bit is already the input format Groq
recommends: no resampling, no encoder, no finalization latency on stop. The WAV
header is 44 bytes written by hand.

Upload size: 32 KB/s → 30 s ≈ 960 KB, 120 s ≈ 3.8 MB. Well under the Groq limit
(25 MB free tier). For slow networks an Opus/AAC encoder via `MediaCodec`
(~20× smaller) can be added later as an option — **not in v1**.

Shorter but less controllable alternative: `MediaRecorder` → `.m4a`. Rejected
because it requires a file on disk, gives no access to audio levels for the VU
meter, and has a slower stop.

### API key storage
Private app `SharedPreferences`, in plaintext. On a non-rooted device that is
the standard threat model and adequate. It should be **documented honestly** in
the README rather than offering false assurance at the cost of 1 MB of Tink.

No key in the repo: the user pastes their own Groq key into settings.

### Configurable base URL
A single `baseUrl` field (default `https://api.groq.com/openai/v1`) makes the
app work against any OpenAI-compatible endpoint: OpenAI itself, a local
`whisper.cpp` server, LocalAI, a self-hosted proxy. Cost: one string. Worth
shipping in v1.

---

## 3. Groq API contract

```
POST {baseUrl}/audio/transcriptions
Authorization: Bearer <GROQ_API_KEY>
Content-Type: multipart/form-data

file            audio.wav (audio/wav)
model           whisper-large-v3-turbo
response_format text                      ← plain-text response, zero JSON parsing
language        it | en | ... (optional; omit for auto-detect)
prompt          vocabulary/proper nouns (optional, large quality win)
temperature     0
```

Errors to handle explicitly (inline message in the IME bar):

| Code | User-facing message |
|---|---|
| 401 | "Invalid API key" → open settings |
| 413 | "Recording too long" |
| 429 | "Rate limit reached, try again" (read `retry-after`) |
| 5xx / timeout | "Network error, try again" |

Timeouts: connect 10 s, read 60 s. No automatic retry in v1 — the audio has
already been dropped from RAM; retrying would mean holding onto it and
complicating the state machine.

---

## 4. Risks and mitigations

| Risk | Severity | Mitigation |
|---|---|---|
| **Microphone access from an IME on Android 14/15** | High | The active, visible IME gets "while-in-use" access (as FUTO Voice Input and Sayboard do). **Verify on a real device in Phase 0**, before writing anything else. Fallback: foreground service with `foregroundServiceType="microphone"`. |
| **An IME cannot request runtime permissions** | Certain | The mic button in `NEEDS_SETUP` launches `SettingsActivity` with `FLAG_ACTIVITY_NEW_TASK`, which requests `RECORD_AUDIO`. |
| Recording not stopped when the user switches app | Medium | Stop + `release()` the `AudioRecord` in `onFinishInput()` and `onWindowHidden()`. |
| Text committed to a dead `InputConnection` | Low | Check `currentInputConnection != null` when returning from the background thread. |
| Perceived latency | Medium | VU meter while recording + spinner with elapsed timer while uploading: the user must always see that something is happening. |

---

## 5. Phases

### Phase 0 — Feasibility spike (~1–2 h)
Goal: eliminate the main risk before investing.
1. `curl` against Groq with a test WAV → verify key, model, response format.
2. Minimal Gradle project (`gradle wrapper` must be bootstrapped — Gradle is not installed).
3. IME skeleton: one button that records 3 s and commits the string `"ok"`.
4. **Install on a real device and verify `AudioRecord` returns non-zero samples from within the IME.**

Exit criterion: audio captured from the IME + a 200 response from Groq.

### Phase 1 — Working MVP
- `Recorder.kt`: AudioRecord on a dedicated thread → PCM in RAM, 120 s cap, WAV header.
- `TranscriptionClient.kt`: hand-rolled multipart over `HttpURLConnection`.
- `DictationImeService.kt`: state machine, tap-to-start / tap-to-stop.
- `SettingsActivity.kt`: API key field + mic permission button.
- `commitText` with smart leading space (based on `getTextBeforeCursor(1, 0)`).

Exit criterion: end-to-end dictation working inside a third-party app.

### Phase 2 — Usability
- Key row: mic, backspace, space, enter, globe (switch IME), cancel while recording.
- VU meter (from the PCM samples already in hand) + recording timer.
- Inline error messages mapped per the table in §3.
- Settings: language, vocabulary prompt, base URL.
- Push-to-talk vs tap-to-toggle switch (default: toggle, better for long dictation).

### Phase 3 — Release
- R8 full mode + `shrinkResources` + `resConfigs("it", "en")`.
- **Measure the APK** and check it against the budget.
- License (GPL-3.0), README covering Groq key setup and an honest note on key storage.
- Fastlane metadata for F-Droid, `minSdk 26` / `targetSdk 36`.
- Signed release on GitHub Releases + F-Droid submission.

### Explicitly out of scope for v1
Local Whisper via whisper.cpp (blows the 10 MB budget), streaming/partial
transcription, VAD with silence auto-stop, transcription history, spoken
punctuation commands, themes.

---

## 6. Essential manifest

```xml
<uses-permission android:name="android.permission.RECORD_AUDIO"/>
<uses-permission android:name="android.permission.INTERNET"/>

<service android:name=".DictationImeService"
         android:permission="android.permission.BIND_INPUT_METHOD"
         android:exported="true">
    <intent-filter><action android:name="android.view.InputMethod"/></intent-filter>
    <meta-data android:name="android.view.im" android:resource="@xml/method"/>
</service>

<activity android:name=".SettingsActivity" android:exported="true">
    <intent-filter>
        <action android:name="android.intent.action.MAIN"/>
        <category android:name="android.intent.category.LAUNCHER"/>
    </intent-filter>
</activity>
```

`res/xml/method.xml` points to `SettingsActivity` via `android:settingsActivity`.
