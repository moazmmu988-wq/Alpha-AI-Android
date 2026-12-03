# Alpha AI - Your Intelligent Android Assistant

Alpha AI is an Android voice assistant app: voice in / voice out, offline device
commands, AI chat with selectable personas, and integration with the Android
default-assistant role so it can be launched like a system assistant.

## Features

- **On-device AI (v3)** - Chat fully offline with a real LLM running locally
  via llama.cpp (`dev.ffmpegkit-maintained:llama-android`). Pick exactly ONE
  of 4 models in the Models tab; it then works with every character (each
  character brings its own personality through its system prompt):
  0.5B Q4_K_M (~0.5 GB, 2 GB RAM), 1.5B IQ4_XS (~0.85 GB, 3 GB),
  3B IQ4_XS (~1.6 GB, 4-6 GB) and 7B IQ4_XS (~3.9 GB, 7-8+ GB).
  Models 1-3 use bartowski's imatrix IQ4_XS quantization - the smartest
  quality-per-byte tradeoff; model 0 stays classic Q4_K_M.
- **Background downloads** - downloads run in a foreground service with a
  progress notification: they keep going when you leave the app, resume
  after interruptions (HTTP Range), and every byte is verified against the
  catalog's exact sizes.
- **Background mode** - a foreground service keeps Alpha AI listening for
  your voice even with the app closed; the mic pauses automatically while
  the assistant speaks and resumes after. Starts again after reboot if on.
- **HD neural voice** - optional on-device neural Arabic voice (Piper
  "Kareem" via sherpa-onnx, vendored under Apache-2.0) that replaces the
  stock Android voice for Arabic replies. English uses the best installed
  Android TTS voice, auto-selected by quality.
- **Four characters, four voices** - Kitty (casual chats and jokes, always
  factually accurate), Stacy (teacher of EVERY school subject including
  science & math, in every language used in Egypt), Alpha (programming
  expert) and Nexus (tech & gadgets expert). Every character speaks
  authentic Egyptian Arabic by default and has its own voice
  (pitch and speed), with voice-test buttons in Settings.
- **Per-character memory** - every conversation is kept on-device per
  character and restored when you come back (clear it from Settings).
- **Voice in / Voice out** - SpeechRecognizer for speech-to-text and
  TextToSpeech for spoken replies (Arabic ar-EG and English).
- **Default assistant support** - Declares a `VoiceInteractionService` and can
  be set as the device's default digital assistant
  (Settings > Apps > Default apps > Digital assistant app), or from the
  in-app "Set as default assistant" button.
- **Offline device commands** - open apps, call contacts, set alarms and
  timers, create calendar reminders, send SMS/WhatsApp messages, web search,
  open Wi-Fi/Bluetooth panels, and toggle the flashlight. English and Egyptian
  Arabic commands are recognized.
- **AI chat** - On-device by default once a model is downloaded, with an
  optional fallback to any OpenAI-compatible chat-completions API. Add your
  key in the app's Settings (More tab): base URL, API key and model name
  (defaults: `https://api.openai.com/v1`, `gpt-4o-mini`). Nothing is baked
  into the APK.
- **Generation settings** - max reply tokens, context size, CPU threads and
  temperature sliders in Settings.
- **One-tap permissions** - on first launch the app asks for every runtime
  permission it can use in one batch: microphone, camera, contacts, phone
  calls, SMS, calendar, location, Bluetooth, notifications and media/storage.
- **Alpha AI UI** - glassy light-blue home screen with stats, AI characters,
  skills and tech stack sections, plus a bottom bar with a center action
  button.

## Build

The APK is built by GitHub Actions (`.github/workflows/android.yml`) on every
push and published as a GitHub Release asset:

**Download the latest APK:**
`https://github.com/moazmmu988-wq/Alpha-AI-Android/releases/latest/download/AlphaAI.apk`

To build locally you need JDK 17 and the Android SDK, then run:

```
./gradlew assembleDebug
```

The output lands in `app/build/outputs/apk/debug/app-debug.apk`.

## Requirements

- Android 8.0 (API 26) or newer
- arm64-v8a device (for the on-device AI engine)
- 0.5-5 GB of free storage per downloaded model (your choice of tier)
- Microphone permission for voice input (optional, asked at runtime)
- Contacts permission for "call ..." commands (optional, asked at runtime)
- Camera permission for the flashlight command (optional, asked at runtime)
