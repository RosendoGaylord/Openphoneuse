# Phase 1 — Official ChatGPT Android Communication Feasibility Report

**Date:** 2026-12-24  
**Target App:** Official ChatGPT Android (`com.openai.chatgpt`, unmodified)  
**Target Device:** Non-root OnePlus 12R running Android 16 (OxygenOS 16)  
**Experimental Branch:** `experiment/chatgpt-android-bridge` (branched from `feature/local-task-memory` at `5460bc1`)

## Executive Summary

OpenAI does **not** expose a public local Android intent, SDK, IPC Binder, or on-device MCP server endpoint for sending prompt text to an existing conversation inside the unmodified `com.openai.chatgpt` app and reading back responses.

Consequently, the **only compliant, non-root, no-API-key, unmodified-APK bidirectional bridge** available on Android 16 is:

1. **Primary:** Accessibility Service Node Tree inspection + `AndroidTextEntry` + Accessibility event monitoring (`ChatGPTCommunicationBridge` + `ChatGPTResponseObserver`).
2. **Optional Auxiliary Backend:** Shizuku (`UserService` via AIDL, UID 2000 ADB shell) for deterministic system operations, UI XML hierarchy dump (`uiautomator dump /dev/tty`), `screencap -p`, and `input tap/swipe/keyevent` fallback when Shizuku is running and authorized.
3. **Fallback Only:** Screenshot-based recognition (`VisionFallbackExecutor`) when neither Accessibility nor Shizuku yields a reliable UI hierarchy.

No private ChatGPT API traffic is intercepted, no auth tokens are extracted, no subscription restrictions are bypassed, and no private app storage is accessed.

---

## Feasibility Matrix (All 7 Investigated Methods)

| # | Method | Feasibility | Bidirectional? | Exact Capabilities & Blockers |
| --- | --- | --- | --- | --- |
| 1 | **Official ChatGPT Apps SDK & MCP** | **Partial / Blocked for local on-device** | Remote only | OpenAI's Apps SDK / MCP Apps standard (stable Jan 2026) supports remote HTTPS MCP servers connected via **ChatGPT Web** (Business, Enterprise/Edu, or eligible Developer Mode accounts), rendering UI inside iframes. Mobile clients have documented limitations for write/argument tool calls, and ChatGPT cannot connect directly to an Android `localhost` endpoint. Requires a remote relay server + account eligibility, so it is **not** a drop-in local bridge for personal Android accounts. |
| 2 | **Android Intents & App Links** | **Partial (Launch / Open conversation only)** | No | `getLaunchIntentForPackage("com.openai.chatgpt")` opens the app. `https://chatgpt.com/c/<conversation-id>` opens an existing conversation. `ACTION_SEND` accepts images/files into the generic/new image-intake composer, **not** an existing conversation. **Blocker:** No public intent, extra, `PROCESS_TEXT`, or custom URI scheme injects prompt text into the composer or triggers Send. |
| 3 | **Accessibility Node Tree Inspection** | **Feasible (Primary)** | Yes (UI-driven) | Luimas already holds an Accessibility Service with `flagRetrieveInteractiveWindows \| flagReportViewIds \| flagIncludeNotImportantViews \| flagInputMethodEditor`. Can read `com.openai.chatgpt` window nodes, locate the editable composer, inspect message bubbles, and click Send. **Risk:** UI layout/semantics (Compose nodes, content descriptions, view IDs) can change across ChatGPT releases and require heuristic scoring + confidence reporting + live verification on the OnePlus 12R. |
| 4 | **Accessibility Event Monitoring** | **Feasible (Primary Observer)** | Read-only signal | `TYPE_WINDOW_STATE_CHANGED`, `TYPE_WINDOW_CONTENT_CHANGED`, and `TYPE_VIEW_TEXT_CHANGED` events scoped to `com.openai.chatgpt` provide real-time activity/change signals for detecting response streaming start, content updates, and quiet-window completion without tight polling. Must be combined with Stop-button detection and debounce because Jetpack Compose emits bursty content-change events. |
| 5 | **Clipboard-based Communication** | **Restricted Fallback** | Write-only from background | Since Android 10 (and strictly enforced on Android 16 / OxygenOS 16), background apps **cannot read** the clipboard unless they have input focus or are the active default IME. Writing to clipboard triggers the system toast ("Luimas pasted from clipboard"). Therefore clipboard is reliable for **exporting/copying** formatted `LUIMAS_V1` results for manual paste or guarded foreground paste via `AndroidTextEntry`, **not** as an automatic background receive channel. |
| 6 | **Screenshot-based Recognition (Fallback)** | **Feasible (Fallback Only)** | Read-only (visual) | Luimas's `takeScreenshot()` works on non-protected windows (and optional Shizuku `screencap -p` where permitted). Useful when WebViews, custom canvases, or missing Accessibility semantics obscure UI elements. Higher latency and non-deterministic; kept strictly as fallback and preserves Luimas's existing screenshot-based AI analysis. |
| 7 | **Shizuku-powered UI Hierarchy Inspection** | **Feasible (Optional Auxiliary)** | Read + input events | Using `dev.rikka.shizuku:api:13.1.5` + official `UserService` AIDL (`ShizukuShellService`, avoiding deprecated `Shizuku#newProcess`), Luimas can run allowlisted `uiautomator dump /dev/tty`, `dumpsys activity`, `wm size`, `screencap -p`, `am start`, and `input tap/swipe/keyevent`. **Tradeoffs:** User must install Shizuku and start it via Wireless Debugging (Android 11–16) after every reboot. `uiautomator dump` is slower than Accessibility IPC (~500–2000 ms) and fails if Accessibility already holds exclusive UIAutomation bridge on some builds. Must stay optional with automatic fallback to Accessibility Service. |

---

## Voice Mode Compatibility Investigation (T12)

ChatGPT Voice Mode (including Advanced Voice Mode) is an **audio-first, full-screen real-time interface**:

- The standard text composer (`EditText`) is **absent** during active Voice Mode.
- No structured text transcript or JSON command tokens are exposed in the Accessibility Node Tree while audio is streaming.
- Injecting text or reading deterministic `LUIMAS_V1` commands is therefore **not feasible during active Voice Mode**.
- `ChatGPTNodeInspector` detects Voice Mode UI indicators (`"end voice"`, `"mute"`, `"listening"`, `"speaking"`, `"advanced voice"`, etc.) with absent composer and cleanly marks the bridge state as `VOICE_MODE_ACTIVE` rather than attempting broken text insertion.
- **Supported alternative:** Keep Luimas's existing voice recognition/TTS pipeline (`LiveVoiceService`) in front of text-mode ChatGPT, or switch ChatGPT back to text mode for structured `LUIMAS_V1` execution.

---

## OnePlus 12R / Android 16 (OxygenOS 16) Considerations

- **Package visibility (`<queries>`):** Android 11+ requires explicit `<package android:name="com.openai.chatgpt" />` and `<package android:name="moe.shizuku.privileged.api" />` in `AndroidManifest.xml` (added in this branch).
- **Aggressive background killing:** OxygenOS 16 may freeze background services or kill Shizuku's wireless debugging daemon after screen lock or reboot. Keep battery optimization disabled for Luimas/Shizuku during device testing and rely on `ShizukuManager`'s binder-dead recovery to fall back immediately to Accessibility.
- **Clipboard privacy toast:** Writing/pasting triggers OxygenOS clipboard access banners. `AndroidTextEntry` already preserves clipboard contents when readable and refuses blind overwrites.
- **Protected windows (`FLAG_SECURE`):** Banking/payment apps and lock screens block both Accessibility screenshots and Shizuku `screencap`. Never attempt to bypass `FLAG_SECURE`.
- **ChatGPT release churn:** `com.openai.chatgpt` ships frequent updates (e.g., `1.2026.x`). Diagnostic tests T01–T12 report exact node classes, view IDs, bounds, and confidence scores so selector heuristics can be calibrated from real OnePlus 12R logs.

---

## Reference Repositories & Licenses

- **`minitap-ai/mobile-use`** (Apache 2.0, Minitap, Inc.) — studied architecture for device controller abstraction, UI hierarchy lookup, post-action verification (`verifier.py`), and bounded retry/replanning. No Python framework code was blindly copied; native Kotlin equivalents were designed for Luimas.
- **`RikkaApps/Shizuku` & `RikkaApps/Shizuku-API`** (Apache 2.0 / MIT) — official `dev.rikka.shizuku:api:13.1.5` and `provider:13.1.5` with `UserService` AIDL pattern (replacing deprecated `Shizuku#newProcess`).
