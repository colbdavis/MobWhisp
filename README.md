# MobWhispr

MobWhispr is a small Android input method for dictating text into any app. This
repository currently contains the **Phase 0 feasibility spike** described in
[`PLAN.md`](PLAN.md).

## What the spike verifies

The keyboard records 16 kHz, mono, 16-bit PCM audio for three seconds. If
`AudioRecord` returns non-zero samples, it inserts the literal text `ok` into
the active text field and writes capture statistics to Logcat. Audio is not
stored or uploaded by this spike.

## Build

Requirements: JDK 17 and Android SDK 36 with Build Tools 36.0.0.

```sh
./gradlew assembleDebug lintDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

## Real-device microphone test

```sh
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb logcat -s MobWhispr
```

1. Open MobWhispr and grant microphone permission.
2. Tap **Enable MobWhispr keyboard** and enable the input method.
3. Open a text field and switch to MobWhispr.
4. Tap **Record 3 s** and speak.
5. Confirm that `ok` is inserted and Logcat reports non-zero samples.

This test must be performed on the Android versions targeted by the risk in
`PLAN.md`, especially Android 14 and 15.

## Groq contract test

Keep the API key outside the repository and provide a local WAV file:

```sh
export GROQ_API_KEY='gsk_...'
curl --fail-with-body \
  --request POST \
  --url https://api.groq.com/openai/v1/audio/transcriptions \
  --header "Authorization: Bearer $GROQ_API_KEY" \
  --form file=@test.wav \
  --form model=whisper-large-v3-turbo \
  --form response_format=text \
  --form temperature=0
```

A plain-text transcription and HTTP 200 satisfy the API half of the Phase 0
exit criterion. Never commit the key or the test recording.
