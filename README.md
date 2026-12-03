# Alpha AI - Your Intelligent Android Assistant

Alpha AI is an Android voice assistant app: voice in / voice out, offline device
commands, AI chat with selectable personas, and integration with the Android
default-assistant role so it can be launched like a system assistant.

## Features

- **On-device AI (v2)** - Chat fully offline with real LLMs running locally
  via llama.cpp (`dev.ffmpegkit-maintained:llama-android`). On first opening a
  character the app offers to download its model from Hugging Face
  (Qwen2.5 / Qwen2.5-Coder Instruct, GGUF q4_k_m). Four size tiers are picked
  to match the phone's RAM: 0.5B (~0.5 GB) for 2 GB devices, 1.5B (~1.1 GB)
  for 3 GB, 3B (~2.1 GB) for 5-6 GB and 7B (~4.7 GB) for 7-8 GB. Downloads
  resume after interruptions and are verified by exact byte size. Manage,
  delete and re-download every model from the Models tab. arm64 devices only.
- **Four characters, four voices** - Kitty (casual chats and jokes, always
  factually accurate), Stacy (teacher of every school subject, in every
  language used in Egypt), Alpha (programming expert, uses Coder models) and
  Nexus (science & math expert). Each has its own system prompt and its own
  TTS voice (pitch and speed), with voice-test buttons in Settings.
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
