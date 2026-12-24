# ChatGPT Android Bridge — Diagnostic Test Report

**Branch:** `experiment/chatgpt-android-bridge`  
**Target Package:** `com.openai.chatgpt` (official, unmodified)  
**Target Device:** OnePlus 12R (Android 16 / OxygenOS 16, non-root)

> **Honesty policy:** No physical OnePlus 12R device is attached to this build environment. All on-device checks below are recorded accurately as **NOT TESTED** until executed physically using the diagnostic screen (**Settings → ChatGPT Bridge (Experimental)**).

## Automated Build & JVM Unit Test Results

- **Gradle `:app:assembleDebug`:** **PASS** (`app/build/outputs/apk/debug/app-debug.apk`, 180 MB, debug-signed, SHA-256 `ec237f9880fa01aae0d5b7466482f8466b6217d8838b9935b88cfe3e0ca8fabe`).
- **Gradle `:app:testDebugUnitTest`:** **PASS** — **2,002 total tests**, **0 failures**, **0 errors**, 1 skipped (**23/23** new tests in `com.phoneuse.bridge.*`).
- **Signing status:** No maintainer release keystore (`~/.openphoneuse/keystore.properties` or `RELEASE_*` env vars) is present in this environment; APK is signed with the standard Android debug key for experimental device testing.
- **On-device verification:** **Round 1 tested on OnePlus 12R (Android 16)** — see findings below; Round 2 retest pending.

## Physical-Device Findings — Round 1 (OnePlus 12R, Android 16)

Confirmed by user on commit `a5c0afa`:
- Luimas successfully opens the official `com.openai.chatgpt` app.
- Luimas successfully inserts the complete `LUIMAS_DIAG_PROBE` message into the ChatGPT composer.
- Manual Send delivers the exact probe; ChatGPT returns valid `LUIMAS_V1` JSON.

Discrepancies observed & root causes fixed in this update:
1. **T01/T02/T09 (`Observed foreground: none`, `nodes=0, pkg=null`):** `AccessibilityTreeReader` skips `OWN_PACKAGE` (`ai.luimas.assistant`) and returns `packageName=null, ownAppInFront=true`. Fixed via `AccessibilityExecutor.inspectForegroundWindow()` checking `ownAppInFront`, `rootInActiveWindow`, and `service.windows` independently, plus `awaitForegroundPackage()`.
2. **T08/T11 (`Text entry verification failed` false negative):** Existing `AndroidTextEntry` insertion visibly succeeded, but its tight 390 ms stale-node poll (`field.refresh()` + `Rect.intersects(bounds, ...)`) failed on ChatGPT's Jetpack Compose multi-line re-layout / keyboard shift. Preserved `AndroidTextEntry` insertion unchanged and added `verifyTextInFreshComposer()` with fresh-node reacquisition and bounded event-driven waiting.
3. **Probe echo misclassification:** `LUIMAS_DIAG_PROBE` itself contains `"protocol":"LUIMAS_V1"`, so it could be mistaken for an assistant reply. Added explicit `isDiagProbeText()` guards in `ChatGPTNodeInspector` and `ChatGPTResponseObserver`.
4. **Shizuku foreground/XML truncation:** `dumpsys activity` exceeds `ShizukuShellService`'s 256 KB cap and `/dev/tty` can fail inside `ProcessBuilder`. Added allowlisted `dumpsys activity activities`, `dumpsys window displays`, and fixed-path `/data/local/tmp/luimas_ui.xml` dump/read fallback with XML entity unescaping.
5. **Send detection, delivery verification & multi-node JSON:** Added clickable-wrapper and non-empty composer-row Send button detection, `waitForMessageSent()` verification, multi-node Compose JSON block reassembly, independent 5-stage reporting (`Insertion`, `Insertion verify`, `Sending`, `Response extract`, `JSON parsing`), and **Manual Send Mode** / **Observe Reply** controls.

---

## Phase 2 — ChatGPT Communication Tester (T01–T12)

| ID | Test Case | On-Device Status | Notes / Verification Target |
| --- | --- | --- | --- |
| **T01** | Detect ChatGPT foreground activity | **NOT TESTED** | Checks `AccessibilityExecutor.foregroundPackage()` (Shizuku fallback) == `com.openai.chatgpt` |
| **T02** | Retrieve Accessibility Node Tree | **NOT TESTED** | Reads `ScreenSnapshot`, records node count & truncation status |
| **T03** | Extract visible assistant response text | **NOT TESTED** | Heuristic extraction via `ChatGPTNodeInspector` (confidence reported) |
| **T04** | Distinguish user vs assistant messages | **NOT TESTED** | Checks explicit labels/viewIds, bubble alignment, and assistant action bar proximity |
| **T05** | Detect response streaming and completion | **NOT TESTED** | Detects Stop button + event stream + quiet-window debounce (JVM logic unit-tested) |
| **T06** | Identify and parse `LUIMAS_V1` commands | **NOT TESTED** (on-device) | Strict schema parser implemented & JVM unit-tested; live screen check runs on device |
| **T07** | Locate ChatGPT input field | **NOT TESTED** | Scores editable non-password nodes near bottom matching composer hints |
| **T08** | Insert text into input field | **NOT TESTED** | Uses `AndroidTextEntry.replace` (SET_TEXT → focused SET → guarded paste → IME commit) |
| **T09** | Locate and activate Send button | **NOT TESTED** | Excludes Voice/Stop/Dictate buttons; requires explicit user tap in diagnostics UI |
| **T10** | Detect next assistant response | **NOT TESTED** | Runs `ChatGPTResponseObserver.awaitNextResponse` with 45s timeout |
| **T11** | Complete bidirectional round trip | **NOT TESTED** | Sends safe `noop` probe, observes completion, parses `LUIMAS_V1` reply |
| **T12** | ChatGPT Voice Mode compatibility | **NOT TESTED** (physically) | Code detects Voice Mode cues & absent composer; see Feasibility Report (`VOICE_MODE_ACTIVE` limitation) |

---

## Phase 3 — Shizuku Integration Probes

| Probe | On-Device Status | Notes |
| --- | --- | --- |
| Shizuku installed & binder detection | **NOT TESTED** | Uses `Shizuku.pingBinder()` + `moe.shizuku.privileged.api` package visibility |
| Permission request & status listener | **NOT TESTED** | Uses `Shizuku.requestPermission()` + result listener |
| `UserService` AIDL binding (`ShizukuShellService`) | **NOT TESTED** | Official replacement for deprecated `Shizuku#newProcess` |
| `wm size` (allowlisted shell) | **NOT TESTED** | Executed via `ProcessBuilder`, validated client + server side |
| `uiautomator dump /dev/tty` | **NOT TESTED** | Watch for conflict with active Accessibility Service on OxygenOS 16 |
| `screencap -p` | **NOT TESTED** | Respects `FLAG_SECURE` |
| `input tap` / `swipe` / `keyevent` | **NOT TESTED** | Strict coordinate/keycode allowlist |
| `am start` (app launching) | **NOT TESTED** | Uses `cmd package resolve-activity --brief` + `am start -n` |
| Timeout & cancellation | **NOT TESTED** | `cancelActive()` calls `process.destroyForcibly()` |
| Disconnect recovery & Accessibility fallback | **NOT TESTED** | Binder dead listener resets state & triggers `ErrorRecoveryManager` fallback |

---

## Phase 6 — Initial Prototype Tasks (1–6)

| # | Prototype Task | On-Device Status | Notes |
| --- | --- | --- | --- |
| 1 | Open Android Settings | **NOT TESTED** | Launches `com.android.settings` & verifies foreground package |
| 2 | Read visible screen content | **NOT TESTED** | Accessibility → Shizuku → Vision fallback chain |
| 3 | Scroll the current page | **NOT TESTED** | Verifies structural/text hash delta after scroll |
| 4 | Enter text into a safe test field | **NOT TESTED** | Uses built-in safe EditText inside `ChatGPTBridgeScreen` |
| 5 | Return the result to ChatGPT | **NOT TESTED** | Copies `LUIMAS_V1` JSON to clipboard; optional insert into ChatGPT composer |
| 6 | Controlled multi-step round-trip task | **NOT TESTED** | Open Settings → Read → Scroll → Return result (Emergency Stop active) |

---

## Known Limitations & Unresolved Issues

1. **No physical device verification yet:** All live `com.openai.chatgpt` selector heuristics (T01–T12), Shizuku Wireless Debugging behavior on OxygenOS 16, and clipboard banner UX require real-device testing on the OnePlus 12R.
2. **ChatGPT UI volatility:** Official ChatGPT Compose semantics may vary across releases; export redacted logs from the diagnostic screen (`Copy` button) to refine `ChatGPTNodeInspector`.
3. **Voice Mode:** Audio-first Voice Mode exposes no text composer or structured command tokens via public Accessibility APIs.
4. **No public ChatGPT send-text intent:** Automatic prompt delivery relies on Accessibility UI automation (never private APIs or token extraction).
5. **Release signing:** No maintainer keystore (`~/.openphoneuse/keystore.properties` or `RELEASE_*` env vars) exists in this environment, so builds here are debug-signed only.

---

## OnePlus 12R Physical Verification Checklist

1. Install the built debug APK alongside existing Luimas (or experimental test install).
2. Enable **Luimas Accessibility Service** and disable aggressive battery optimization for Luimas.
3. Open **Settings → ChatGPT Bridge (Experimental)** and verify environment status detects `com.openai.chatgpt`.
4. Launch official ChatGPT, open a disposable test chat, switch back or use **Open ChatGPT**, then run **T01–T07, T12** (safe read-only tests).
5. Test **T08 → T09 → T10 → T11** using a harmless test conversation.
6. Test **Voice Mode** in ChatGPT and re-run **T12** to confirm `VOICE_MODE_ACTIVE` detection.
7. Optionally install & start **Shizuku** via Wireless Debugging, tap **Grant Shizuku**, and run **Probe Shizuku**. Test stopping Shizuku mid-run to confirm clean Accessibility fallback.
8. Run Prototype Tasks **1–6** and test **STOP** (Emergency Stop).
9. Tap **Copy** under **Diagnostic Logs** and share the redacted output to record actual PASS/FAIL results.
