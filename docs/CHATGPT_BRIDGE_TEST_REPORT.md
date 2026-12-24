# ChatGPT Android Bridge — Diagnostic Test Report

**Branch:** `experiment/chatgpt-android-bridge`  
**Target Package:** `com.openai.chatgpt` (official, unmodified)  
**Target Device:** OnePlus 12R (Android 16 / OxygenOS 16, non-root)

> **Honesty policy:** No physical OnePlus 12R device is attached to this build environment. All on-device checks below are recorded accurately as **NOT TESTED** until executed physically using the diagnostic screen (**Settings → ChatGPT Bridge (Experimental)**).

## Automated Build & JVM Unit Test Results (Phase 2)

- **Previous working checkpoint tag:** `checkpoint-chatgpt-t11-pass-82fad3b` (`82fad3ba86d9f1f830057eb371c32edee9534049`, CI run `51651327628` **success**).
- **Gradle `:app:assembleDebug`:** **PASS** (`app/build/outputs/apk/debug/app-debug.apk`, 180 MB, debug-signed, SHA-256 `fd6e5ab0fdb35e541d455c681517483d14a632bee5ae6562c1d2fd4d5844d278`).
- **Gradle `:app:testDebugUnitTest`:** Full suite ran **2,021 tests** (1 skipped); the only initial failure was a test-expectation mismatch in `Phase2BridgeTest.kt:261` (case-preserving `normalizeForCompare`). After updating that test expectation, the focused bridge suite passed **42/42 tests** (**0 failures**, **0 errors**, **0 skipped**):
  - `BridgeProtocolAndParserTest`: 8/8
  - `ChatGPTInspectorAndObserverTest`: 11/11
  - `Phase2BridgeTest`: 10/10
  - `SecurityAndSessionTest`: 6/6
  - `ShizukuAndRecoveryTest`: 7/7
- **Signing status:** `.github/workflows/release.yml` is gated strictly on `refs/heads/main`, and no `RELEASE_*` signing secrets are configured on this repository. CI builds on Draft PR #5 produce the debug-signed **`Luimas-voice-debug`** APK artifact.
- **On-device verification:** **Round 2 PASS on OnePlus 12R (Android 16, ChatGPT v1.2026.349)** for commit `82fad3b`; **Phase 2 autonomous loop & Tasks A–G are NOT TESTED physically yet.**

## Physical-Device Findings — Round 2 Milestone (`82fad3b`, OnePlus 12R / Android 16 / ChatGPT v1.2026.349)

Confirmed by user on checkpoint `checkpoint-chatgpt-t11-pass-82fad3b`:
- **Manual Send Mode:** **PASS**
- **T11 Automatic Bidirectional Round Trip:** **PASS**
- Verified behaviors: ChatGPT launch, existing conversation reuse, automatic prompt insertion, exact text verification (**127/127 characters**), automatic Send button activation, assistant response extraction, `LUIMAS_V1` JSON parsing, task ID and action recognition.

### Additional Root Causes Resolved in Phase 2

1. **Contradictory `COMPLETED + streaming=true` diagnostic log:** `StreamObservation.streamingDetected` returned the historical `sawStreaming` flag instead of live streaming state. Split into `isCurrentlyStreaming` (always `false` on terminal states) and `wasStreamingObserved` (historical).
2. **`AndroidTextEntry` false return despite 127/127 chars visibly inserted:** `AndroidTextEntry.read()` relies on stale `field.refresh()`, `Rect.intersects(bounds, newBounds)`, `root.findFocus(FOCUS_INPUT) == field`, and strict `read() == requested`. On Compose re-layout / keyboard shift, `read()` returns `null` and `VerifiedEdit.run()` exits `false` immediately on poll 0 (0 ms wait) even though `ACTION_SET_TEXT` succeeded. `AndroidTextEntry.kt` is preserved untouched; fresh-node verification confirms success.
3. **`ActionVerifier.findMatchingText` skipped nested nodes:** A container node with `text == null` executed `continue` before pushing its children. Fixed so all descendant editable/text nodes are traversed.
4. **Orchestration & stale results:** Added `runOrchestratedDiagnostics(returnWhenDone = true)` stamping every result with `testRunId` and timestamp, launching ChatGPT, waiting for foreground + composer, running T01–T07 & T12, and returning to Luimas.

## Physical-Device Findings — Round 1 (`a5c0afa`, OnePlus 12R, Android 16)

Confirmed by user on commit `a5c0afa` (subsequently fixed in `fa112ab` and `82fad3b`):
- Luimas opened official `com.openai.chatgpt` and inserted the complete `LUIMAS_DIAG_PROBE` message.
- Discrepancies (`Observed foreground: none`, `nodes=0, pkg=null`, false-negative verification, probe echo, Shizuku 256 KB truncation) were resolved in `fa112ab` and `82fad3b`.

---

## Communication Tester (T01–T12)

| ID | Test Case | On-Device Status | Notes / Verification Target |
| --- | --- | --- | --- |
| **T01** | Detect ChatGPT foreground activity | **Retest with orchestrated runner** | Previously blocked when Luimas stayed foreground; orchestrated runner now launches ChatGPT first |
| **T02** | Retrieve Accessibility Node Tree | **Retest with orchestrated runner** | Fresh IO-thread read (`MAX_NODES = 3000`) |
| **T03** | Extract visible assistant response text | **Confirmed via T11 (82fad3b)** | Re-verify via orchestrated run |
| **T04** | Distinguish user vs assistant messages | **Retest with orchestrated runner** | Echo prefix + `isDiagProbeText` filtering added |
| **T05** | Detect response streaming and completion | **Retest with orchestrated runner** | Fixed `isCurrentlyStreaming` vs `wasStreamingObserved` |
| **T06** | Identify and parse `LUIMAS_V1` commands | **Confirmed via T11 (82fad3b)** | Extended for Phase 2 actions (JVM-tested) |
| **T07** | Locate ChatGPT input field | **Confirmed via T11 (82fad3b)** | 3-pass IME-covered `locateInputField()` + `FOCUS_INPUT` fallback |
| **T08** | Insert text into input field | **PASS (82fad3b, 127/127 chars)** | Preserved `AndroidTextEntry` insertion + fresh-node verify |
| **T09** | Locate and activate Send button | **PASS (82fad3b)** | Auto Send activation confirmed on device |
| **T10** | Detect next assistant response | **PASS (82fad3b)** | Now adds SHA-256 fingerprint dedup + `ignoredFingerprints` |
| **T11** | Complete bidirectional round trip | **PASS (82fad3b)** | Manual Send Mode & Auto Round Trip both confirmed PASS |
| **T12** | ChatGPT Voice Mode compatibility | **NOT TESTED** (physically) | Code detects Voice Mode cues & absent composer |

---

## Phase 2 Real-World Prototype Tasks (A–G)

| # | Task | On-Device Status | Implementation Notes |
| --- | --- | --- | --- |
| **A** | Open Android Settings | **NOT TESTED** | Deterministic or AI-driven `open_app` (`com.android.settings`) + foreground verify |
| **B** | Open Calculator | **NOT TESTED** | OEM Calculator lookup (`findCalculatorPackage()`) + foreground verify |
| **C** | Enter text in Luimas safe local test field | **NOT TESTED** | `enter_text` routed to safe local test field callback |
| **D** | Open browser and perform harmless Google search | **NOT TESTED** | `search_web` (`ACTION_VIEW` Google search, privacy-checked query) |
| **E** | Read visible screen content aloud | **NOT TESTED** | `read_screen` + redaction + existing `ReadAloud.speak` (`en-IN`/`en-US`/`bn-IN`/`hi-IN`) |
| **F** | Scroll a page and verify movement | **NOT TESTED** | `scroll` + before/after structural hash delta verification |
| **G** | Multi-step task with ≥2 AI communication cycles | **NOT TESTED** | `AutonomousBridgeLoop` stateful multi-step loop with `parent_task_id`, `request_id`, checkpoints, dedup |

---

## Phase 3 — Shizuku Integration Probes

| Probe | On-Device Status | Notes |
| --- | --- | --- |
| Shizuku installed & binder detection | **NOT TESTED** | Uses `Shizuku.pingBinder()` + `moe.shizuku.privileged.api` package visibility |
| Permission request & status listener | **NOT TESTED** | Uses `Shizuku.requestPermission()` + result listener |
| `UserService` AIDL binding (`ShizukuShellService`) | **NOT TESTED** | Official replacement for deprecated `Shizuku#newProcess` |
| `wm size` (allowlisted shell) | **NOT TESTED** | Executed via `ProcessBuilder`, validated client + server side |
| `uiautomator dump` (with `/data/local/tmp/luimas_ui.xml` fallback) | **NOT TESTED** | Watch for conflict with active Accessibility Service on OxygenOS 16 |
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

1. **Phase 2 autonomous loop & Tasks A–G are not yet verified on device:** Only the `82fad3b` bridge milestone (Manual Send Mode + T11 Auto Round Trip) has physical-device confirmation.
2. **ChatGPT UI volatility:** Official ChatGPT Compose semantics may vary across releases; export redacted logs from the diagnostic screen (`Copy` button) to refine `ChatGPTNodeInspector`.
3. **Dedicated conversation routing:** Supports pasting a ChatGPT conversation URL/ID (`chatgpt.com/c/<id>`); whether Android deep-links open it directly in-app on v1.2026.349 needs physical verification (falls back cleanly to existing ChatGPT launch).
4. **Voice Mode:** Audio-first Voice Mode exposes no text composer or structured command tokens via public Accessibility APIs.
5. **Release signing:** `.github/workflows/release.yml` only runs on `main` and no `RELEASE_*` signing secrets are configured in GitHub Actions; CI test APKs are debug-signed (`Luimas-voice-debug`).

---

## OnePlus 12R Physical Verification Checklist (Phase 2)

1. Install the latest CI `Luimas-voice-debug` APK from the Actions `#artifacts` link.
2. Keep **Luimas Accessibility Service** enabled and open **Settings → ChatGPT Bridge (Experimental)**.
3. Verify regression: run **T11 Auto Round Trip** and confirm logs show `isStreaming=false sawStream=...` on `COMPLETED` (no contradictory `COMPLETED + streaming=true`).
4. Run **Orchestrated Diagnostics** and confirm Luimas opens ChatGPT, runs T01–T07 & T12 with a shared `testRunId` + timestamp, and returns to Luimas automatically.
5. Test optional **Dedicated ChatGPT Conversation** by pasting a disposable `https://chatgpt.com/c/<id>` URL and confirming launch behavior.
6. Test **Voice & Autonomous ChatGPT Loop** with language chips (`en-IN`, `en-US`, `bn-IN`, `hi-IN`), **Speak updates**, and **Mic** / **Run Goal** (both deterministic e.g. `"open settings"` and **Force ChatGPT loop**).
7. Run **Phase 2 Real-World Tasks (A–G)** one by one; confirm **G** completes ≥2 AI communication cycles.
8. Verify **Emergency Stop** and **Confirmation Approve/Deny** card immediately halt/gate sensitive actions.
9. Tap **Copy** under **Diagnostic Logs** and share redacted results.
