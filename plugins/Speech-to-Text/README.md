# Speech to Text plugin for Code on the Go

**The AI Core addon is optional.** Without it, this plugin is plain dictation —
it writes what you say at the cursor. With AI Core installed, it turns the
transcript into code instead.

Voice-to-code. Adds a **Voice to Code** button to the editor toolbar: tap it,
speak, and the recognized text — or code generated from it — is inserted at the
cursor. Speech recognition uses Android's `SpeechRecognizer` (on-device when
available); code generation is delegated to the companion `ai-core` plugin.

> Code generation has **no compile-time dependency** on `ai-core`; the LLM
> service is resolved at runtime. Install **`ai-core` first** for voice→code.
> Without it, the raw transcript is inserted instead.

## Architecture

```
┌──────────────────────────┐
│  speech-to-text (this)   │  ← toolbar button, SpeechRecognizer, insert at cursor
└────────────┬─────────────┘
             │ SharedServices (runtime) → LlmInferenceService (optional)
             ▼
┌──────────────────────────┐
│  ai-core                 │  ← turns the transcript into code
└──────────────────────────┘
```

## Features

- "Voice to Code" toolbar action (`UIExtension`), enabled only while a file is open
- Dynamic icon: mic (idle) → waves (recording) → spinner (processing)
- On-device speech recognition preferred, with network fallback
- Optional LLM code generation from the transcript via `ai-core`
- Inserts the result at the editor cursor

## Permissions

Android (`uses-permission`): `RECORD_AUDIO`.

Plugin (`plugin.permissions`): `filesystem.read`, `filesystem.write`.

| Permission | Why |
|---|---|
| `RECORD_AUDIO` | capture microphone audio for recognition |
| `filesystem.write` | insert transcribed/generated text into the open file |
| `filesystem.read` | read editor/file context |

Speech recognition runs through Android's `SpeechRecognizer` and code
generation through `ai-core`'s local backend, so the plugin itself makes no
network calls and bundles no native code.

`RECORD_AUDIO` is a runtime (dangerous) permission: it is requested on first tap
of the button, not at load. If denied, the plugin degrades gracefully (no voice
capture) and can still insert LLM output. Microphone audio is captured only
while recording and is not stored by the plugin. When `ai-core`'s **Gemini**
backend is selected, the transcript is sent to Google over HTTPS; the **Local**
backend keeps everything on-device.

## Building

Prerequisites: Android SDK (API 33+), JDK 21. Create `local.properties` with
`sdk.dir=...`.

```bash
cd plugins/Speech-to-Text
./gradlew assemblePlugin          # release  -> build/plugin/speech-to-text.cgp
./gradlew assemblePluginDebug     # debug variant
```

The build resolves `plugin-api.jar` from the repo-root `../../libs/`.

## Installation

1. (Optional but recommended) Build and install **`ai-core` first** for
   voice→code (see [`../ai-core/README.md`](../ai-core/README.md)).
2. Build this plugin, install `build/plugin/speech-to-text.cgp` via
   Code on the Go's Plugin Manager, and restart the IDE.
3. Open a file, tap the microphone in the editor toolbar, grant the microphone
   permission on first use, and speak.

## Key classes

- `SpeechToTextPlugin.kt` — toolbar action, `SpeechRecognizer` lifecycle,
  transcript handling, editor insertion

## License

GPL-3.0 — same as AndroidIDE / Code on the Go.
