# NanoChat

A small on-device chat app for Pixel 11 Pro that runs Gemini Nano locally through AICore
(ML Kit GenAI Prompt API `com.google.mlkit:genai-prompt:1.0.0-beta5`).

- **Fast / Full**: switches between `nano-v4-fast` and `nano-v4-full`. It uses the preview channel and falls back to stable.
- **Thinking**: turns on Nano's reasoning mode. The thoughts appear in a collapsible section.
- **Voice & Neural TTS**: a mic button dictates on-device with ML Kit speech recognition (`genai-speech-recognition`, alpha), and spoken playback uses ML Kit GenAI Neural Text-to-Speech (`genai-text-to-speech`, alpha) with automatic Android `TextToSpeech` fallback.
- **Attachments & Document Scanner**: the **+** button adds photos, camera shots, PDFs, text files, and ML Kit Document Scanner captures (`play-services-mlkit-document-scanner`).
  - Images go straight to Nano (about 270 tokens each, up to 4 per message).
  - Text and PDF files are turned into text and put in the prompt, cut to fit the model's cap. Scanned PDFs run through on-device ML Kit OCR (`play-services-mlkit-text-recognition`), falling back to rendering the first two pages as images when needed.
- **Web search**: the **Web** chip lets Nano call the `webSearch` tool (native function calling, standardized to `camelCase` across all tools with normalized fallback lookup). Searches go to the [Brave Search API](https://brave.com/search/api/), so add a free key in Settings → Web search. Replies show a collapsible Sources list and cite results as [1], [2].
- **Offline Wikipedia**: an optional ~5 GB on-device English Wikipedia SQLite FTS5 knowledge base (`enwiki-nano.db`, ~300k–350k pruned full-length articles) lets Nano call `searchWikipedia` and `readWikipediaArticle` 100% offline. Build the database with [tools/wiki-builder/README.md](tools/wiki-builder/README.md) and load or scan it in Settings → Offline Wikipedia.
- **On-device semantic retrieval & Prefix Caching**: when EmbeddingGemma (`genai-embedding`) is available, oversized Notebook projects select query-relevant document excerpts and in-chat Find blends lexical and semantic matches; `FULL` text-only Notebook/system-prompt turns also leverage ML Kit Prefix Caching (`PromptPrefix`) with automatic fallback.
- **Android AppFunctions**: exposes `searchConversations`, `listSavedMiniApps`, `searchOfflineWiki`, `readOfflineWikiArticle`, and `askNanoChat` via `androidx.appfunctions` (`NanoChatAppFunctionService`), honoring biometric lock state.
- **Saved chats**: stored in Room. You can rename and delete them, and each chat keeps its own mode.
- **Home screen widget**: has an "Ask Nano…" bar, Fast/Full and Thinking chips, and shows the last reply.
  - The Ask bar opens a floating quick-ask panel. AICore only runs inference while the app is in the foreground.
  - You can add the widget from Settings or from the launcher's widget picker.

## Build & install
```bash
./gradlew assembleDebug testDebugUnitTest
adb install -r app/build/outputs/apk/debug/app-debug.apk
# Minified build (signed with the debug key)
./gradlew assembleRelease
```
- JDK: Android Studio's JBR. SDK: `~/Android/Sdk` (set in `local.properties`). The NDK isn't needed.
- In debug builds, you can open the quick-ask panel from adb: `adb shell am start -n dev.nanochat/.widget.QuickAskActivity`.

## Notes
- Thinking mode (`enableThinking`, `thoughtProcess`), Prefix Caching (`PromptPrefix`), and function calling (`genai-schema`) run through `genai-prompt:1.0.0-beta5` with automatic fallback; see `StreamAccumulator` for the streaming thought quirks seen on the device.
- The model accepts `getTokenLimit()` tokens (32K on nano-v4), but on-device recall tests showed it is only reliable up to ~8K on Fast and ~24K on Full. History is therefore capped per mode (`NanoMode.historyCap`), and `HistoryTrimmer` drops the oldest turns to fit. Rerun the test with the debug-only `ContextProbeActivity`.
- Multimodal findings on nano-v4 (probed with the debug-only `MultimodalProbeActivity`, `EngineProbeActivity` and `AttachProbeActivity`):
  - Streamed text also carries raw `<ctrl42>call:…` markup when the model calls a tool, so `PromptFormat.visibleText` hides it.
  - Fast with thinking on fails with a compute error once a function response is in the prompt, so thinking is turned off for that round on Fast.
  - Only the search query leaves the phone. Images, documents and chat history stay on-device.
- ML Kit needs the keep rules in `app/proguard-rules.pro`. Without them, release builds crash on the first request.
