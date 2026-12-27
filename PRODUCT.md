# Product

<!-- impeccable:product-schema 1 -->

## Platform

android

## Users

- **Primary users:** Daily Android users reading foreign-language chat rooms (Dear U bubble, WhatsApp, LINE, KakaoTalk, Weverse, etc.) where message text cannot be freely selected or copied.
- **Core situation & job:** Opening a chat directly from a notification tap on their phone and immediately understanding slang-heavy, multi-turn conversational messages in place, while occasionally drafting natural Korean replies, recording translated demos, or archiving chronological chat histories.

## Product Purpose

ContextLens translates third-party chat screens in place on Android with full conversational context (glossary normalization, reply-to threading, and per-room sliding context window), without requiring users to switch apps, take manual screenshots, or copy-paste text.

Success means:
- Tapping a chat notification enters translation automatically and leaving the chat app stops the overlay service completely with no lingering notifications.
- Translations stay readable and aligned on top of original bubbles without flickering or covering chat headers/timestamps.
- One-handed floating controls stay unobtrusive while keeping every active mode (live translation, paused, burst capture, screen recording, reply helper) immediately clear and consistent regardless of activation order.

## Positioning

- **Zero-screenshot, zero-OCR Accessibility tree direct reading (A1):** Extracts exact chat text, timestamps, date dividers, reply quotes, and native emojis directly from Android's official `AccessibilityService` in ~2ms with zero OCR typos and zero image uploads.
- **Strict local-first privacy & BYOK:** Never uploads screenshots or audio; sends only plain text and room-isolated conversation context directly to the user's own LLM API keys (DeepSeek, Qwen, Gemini, OpenAI, Kimi, Anthropic, or custom OpenAI-compatible endpoints).
- **Context-aware chronological memory:** Maintains per-room Room SQLite timelines with date-divider boundaries, burst-capture ingestion, and slang glossary injection so short/ambiguous replies translate accurately.

## Operating Context

- **Primary environment:** Native Android 10–15 smartphones (Samsung One UI and standard Android), operated one-handed with the thumb inside live third-party chat apps.
- **Key workflows:**
  1. **Zero-touch daily reading:** Bind target apps once -> tap incoming chat notification -> auto-wake overlay -> scroll to read -> leave app -> auto-stop service and clear notifications.
  2. **Burst archive & async translate:** Enable Burst Capture (極速純掃描) -> rapidly flick upward through history -> tap to finish and batch-translate into Room history.
  3. **Screen recording:** Record either raw chat screen or composited translation + floating controls (for sharing demos such as WhatsApp), combinable with Burst Capture in any order.
  4. **Reply helper:** Open keyboard in chat -> translate Chinese draft into natural Korean using recent room context -> one-tap copy.

## Capabilities and Constraints

- **Confirmed capabilities:**
  - Floating orb overlay + quick menu (Pause/Resume, Burst Capture, Screen Recording, Korean Reply Helper, Stop Service), Notes drawer, Reply Helper card, and opaque per-bubble translation window pool.
  - Multi-provider encrypted API key profiles (`EncryptedSharedPreferences`), auto-saving Settings, unified diagnostic log export, and one-tap data reset preserving API keys and settings.
- **Hard constraints:**
  - Must use only official Android APIs (`AccessibilityService`, `TYPE_APPLICATION_OVERLAY`, `MediaProjection` on demand for recording).
  - Screenshots (`AccessibilityService.takeScreenshot`) and in-app Video Import remain disabled/commented out to avoid battery/CPU waste.
  - Floating controls must never block chat bubbles, timestamps, or chat headers, and must remain effortless to reach with one hand.
  - Private idol names, chat screenshots, API keys, and `.apk` binaries must never be committed to the public repository.

## Brand Commitments

- **Product name:** ContextLens
- **Language & voice:** Traditional Chinese UI copy by default, concise and direct, avoiding technical jargon in user-facing labels.
- **Public repository:** `kenchan1221/contextlens-realtime-ocr-translator`

## Evidence on Hand

- Production Android Kotlin codebase under `android/app/src/main/java/com/contextlens/translator/` (including `TranslatorOverlayService.kt` for the floating orb, quick menu, and bubble window pool, and `MainActivity.kt` for Jetpack Compose tabs).
- Shared Korean casual slang glossary (`shared/glossaries/korean_casual_v1.json`) and 120-item synthetic Golden Dataset (`eval/`).
- Real-device Samsung Android screenshots and diagnostic logs from live Dear U bubble sessions.

## Product Principles

1. **Unobtrusive & thumb-friendly first:** Floating controls must never cover chat bubbles or timestamps and must be comfortable to trigger one-handed.
2. **Zero-presence lifecycle:** Wake automatically when entering a bound chat app; stop completely and clear notifications the moment the user leaves.
3. **Unambiguous, order-independent state:** Every combination of live translation, pause, burst capture, and screen recording must present one consistent, immediately readable state regardless of which mode was enabled first.
4. **Local-first privacy:** Only plain text leaves the device to the user's chosen LLM endpoint; never upload images or audio.
5. **Fast, flicker-free reading:** Dismiss cleanly on real scroll movement, stay rock-steady when stationary, and re-attach seamlessly after scrolling stops.

## Accessibility & Inclusion

- Target Android 10–15 devices with Material Design 3 touch-target minimums (at least 48×48 dp interactive targets), clear state contrast independent of color alone (distinct icons/badges alongside color/stroke cues), and `sp`-scaled typography respecting system font scale.
