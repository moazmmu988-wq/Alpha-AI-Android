# Alpha AI - Your Intelligent Android Assistant

Alpha AI is an Android voice assistant app: voice in / voice out, offline device
commands, AI chat with selectable personas, and integration with the Android
default-assistant role so it can be launched like a system assistant.

## Features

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
- **AI chat** - Talk to Alpha, Stacy or Nexus. Uses any OpenAI-compatible
  chat-completions API. Add your key in the app's Settings (More tab):
  base URL, API key and model name (defaults: `https://api.openai.com/v1`,
  `gpt-4o-mini`). Nothing is baked into the APK.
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
- Microphone permission for voice input (optional, asked at runtime)
- Contacts permission for "call ..." commands (optional, asked at runtime)
- Camera permission for the flashlight command (optional, asked at runtime)
