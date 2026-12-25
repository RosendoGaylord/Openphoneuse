# ChatGPT Android Bridge — Diagnostic Test Report

**Branch:** `experiment/chatgpt-android-bridge`  
**Target Package:** `com.openai.chatgpt` (official, unmodified)  
**Target Device:** OnePlus 12R (Android 16 / OxygenOS 16, non-root)

> **Honesty policy:** No physical OnePlus 12R device is attached to this build environment. All on-device checks below are recorded accurately as **NOT TESTED** until executed physically using the diagnostic screen (**Settings → ChatGPT Bridge (Experimental)**).

## Automated Build & JVM Unit Test Results (Phase 3.3)

- **Rollback checkpoints:** `checkpoint-pre-phase33` (`f22fbe6`, Phase 3.2 CI `51807220961` GREEN) · `checkpoint-phase33` (Phase 3.3 HEAD).
- **Gradle `:app:assembleDebug`:** **PASS** (`app/build/outputs/apk/debug/app-debug.apk`, 181 MB, debug-signed, SHA-256 `bd38f0289aa5c7c31ee3797978213ba0a661fbc18c317b896ec4c59c952e407c`).
- **Gradle `:app:lintDebug`:** **PASS** (0 errors).
- **FreeAi Node tests (`freeai-worker/test/worker.test.js`):** **9/9 PASS**.
- **Gradle `:app:testDebugUnitTest` (FULL suite):** **PASS** — **2,113 total tests**, **0 failures**, **0 errors**, **1 skipped** (**134/134** bridge tests):
  - `BridgeProtocolAndParserTest`: 8/8
  - `ChatGPTInspectorAndObserverTest`: 11/11
  - `Phase21ReliabilityTest`: 9/9
  - `Phase22ReliabilityTest`: 19/19
  - `Phase23ReliabilityTest`: 5/5
  - `Phase24HybridTest`: 6/6
  - `Phase2BridgeTest`: 10/10
  - `Phase30FreeAiTest`: 3/3
  - `Phase31HotfixRoutingTest`: 7/7
  - `Phase31RoutingTest`: 3/3
  - `Phase32MultiIntentTest`: 10/10
  - `Phase33ReliabilityTest`: 30/30
  - `SecurityAndSessionTest`: 6/6
  - `ShizukuAndRecoveryTest`: 7/7

### Phase 3.3 Confirmed Root Causes vs. Unconfirmed Hypotheses
- **Confirmed in code:**
  - `LOOP_DETECTED` on 3rd scroll across ChatGPT & FreeAi (`admitCommand` called without `screenHash` or `allowIntentionalRepeat`).
  - False `BOUNDARY_REACHED` while `scroll_more=true` (stopped on 1st unchanged snapshot hash).
  - False `FOREGROUND_CHANGED(null -> pkg)` (`beforePackage` read from `history.lastOrNull()?.fromPackage`).
  - `sem=0` & `actMs=0` (`strField` ignored numeric JSON primitives; `actionDurationMs` omitted), `backend=none` (ignored `source`), `TASK_FAILED` logging `TARGET_STATE_ACHIEVED`, `go_home` passing while ChatGPT stayed foreground.
  - Calculator partial keypad captures caused by 450 ms snapshot cache, single retry, 55 ms post-Clear delay, and missing Shizuku XML fallback.
  - DeepSeek French output allowed because prompts lacked language directives and `SPEAK` had no mismatch guard.
  - Test-caught bugs fixed before push: `TargetNavigationTracker` missing `"open_settings"` delegation, `ScrollController` container scoring letting area beat axis match + clock-only edge labels, and `ProgressClassifier.semanticFingerprint` dropping single-line previews lacking a header.
- **Unconfirmed hypotheses (needs OnePlus 12R test):**
  - Whether OxygenOS 16 Calculator also briefly hides sibling keypad nodes (`covered`/invisible) during Clear animation beyond cache staleness — `awaitCalculatorKeypadReady` + Shizuku fallback mitigates both.

### Phase 3.3 OnePlus 12R Physical Verification Plan (ALL **NOT TESTED** YET)

| # | Command / Check | Mode | Expected | Status |
|---|---|---|---|---|
| 1 | `"Open Settings and scroll down 5 times slowly. Do not click anything."` | Local / ChatGPT / FreeAi | All 5 scrolls verified locally (`count=5/5`, no `LOOP_DETECTED`, no premature ChatGPT return) | **NOT TESTED** |
| 2 | `"Open Calculator and calculate 572 multiplied by 36."` | ChatGPT Bridge & FreeAi | `20592` verified via native keypad after Clear & target restore (no digit-5 missing) | **NOT TESTED** |
| 3 | Repeat #2 when `572×36 = 20592` is already shown | ChatGPT / FreeAi | Reuses verified existing state without needless Clear | **NOT TESTED** |
| 4 | `"Open Battery settings and tell me my battery percentage."` | ChatGPT / FreeAi | Opens Battery (`com.oplus.battery` or Settings), speaks %; `PARTIALLY_COMPLETED` if page fails | **NOT TESTED** |
| 5 | `"Open Settings and tell me what you see."` (with `en-IN`) | FreeAi DeepSeek / GPT5 | Spoken in English (`en-IN`), French blocked if returned | **NOT TESTED** |
| 6 | Check `ActionDiag` log output | Logcat / Diagnostics | Real `sem>0`, `actMs>0`, `gestMs`/`stabMs`/`verMs`, `aiMs` vs `cumAiMs`, `backend=native_android_api`, no `null->pkg` | **NOT TESTED** |
| 7 | T11 Round Trip + Local multi-intent + EN/BN/HI math | ChatGPT / Local | Existing behavior & 1–14 ms local latency preserved | **NOT TESTED** |
| 8 | Original Luimas Home chat & voice | Original | Completely unaffected | **NOT TESTED** |

---

## Automated Build & JVM Unit Test Results (Phase 2.2)

- **Rollback checkpoints:**
  - `checkpoint-pre-phase22-74c92fd` (`74c92fd`)
  - `checkpoint-phase21-device-pass` (`5d930d1`, Task G PASS on OnePlus 12R: 3 cycles, 21.785 s, 4,277 chars, `steps=3`)
  - `checkpoint-phase2-d29064b` (`d29064b`) · `checkpoint-chatgpt-t11-pass-82fad3b` (`82fad3b`)
- **Gradle `:app:assembleDebug`:** **PASS** (`app/build/outputs/apk/debug/app-debug.apk`, 181 MB, debug-signed, SHA-256 `482ddc1b3eb7a427bfeb4be14f812a82095f69b2b185fb73dd83ee7ddf1c0eef`).
- **Gradle `:app:testDebugUnitTest` (FULL suite):** **PASS** — **2,049 total tests**, **0 failures**, **0 errors**, **1 skipped** (**70/70** bridge tests):
  - `BridgeProtocolAndParserTest`: 8/8
  - `ChatGPTInspectorAndObserverTest`: 11/11
  - `Phase21ReliabilityTest`: 9/9
  - `Phase22ReliabilityTest`: 19/19
  - `Phase2BridgeTest`: 10/10
  - `SecurityAndSessionTest`: 6/6
  - `ShizukuAndRecoveryTest`: 7/7
- **On-device status:** **All Phase 2.2 changes are NOT TESTED physically yet.** No Android hardware is attached to this environment.

## Confirmed Root Causes vs. Unconfirmed Hypotheses (from OnePlus 12R Testing)

### Confirmed from Code + Device Evidence
1. **Truncated Settings preview & 136 vs 22 nodes (Test E):** `AccessibilityTreeReader` puts `TYPE_SYSTEM` windows in `roots`, and `BridgeActionExecutor` passed `maxNodes = 200` raw nodes plus `.take(1200)` / `.take(500)` mid-line truncation. Fixed via `SemanticScreenBuilder` (target-only roots, full `MAX_NODES = 3000` read, line-intact viewport output, `raw/vis/sem/shown` counts).
2. **Calculator package guessing (Test B):** Installed-app resolver (`PhoneIndex`) was not wired into `AutonomousBridgeLoop`, causing guessed failures (`com.coloros.calculator`, `com.google.android.calculator`) before finding `com.oneplus.calculator`. Fixed via `BridgeAppResolver`.
3. **Browser premature `UNCERTAIN` & failed `EMPTY_FIELD` exit (Test C):** `SEARCH_WEB` only waited 450 ms before reading Chrome, and `insertAndVerifyMessage` had no bounded retry/recovery after 10 empty fresh-node checks. Fixed via `awaitBrowserSearchReady()` (up to 4.5 s) and 2-attempt composer recovery (`ACTION_FOCUS` + `ACTION_SET_TEXT`, then guarded paste for non-sensitive prompts) + anti-duplicate send post-check.
4. **Misleading failure logs:** `AutonomousBridgeLoop` previously called `sessionManager.completeActive()` before `failLoop()`. Fixed via `TaskSessionManager.failActive()`.
5. **Rigid 8-step cap & wasted scroll cycles (Test E):** Added `scroll_and_click`, `execute_batch`, and `AdaptiveBudget`.

### Unconfirmed Hypotheses (Needs On-Device Verification)
- **OnePlus Calculator state revert (`3÷20` returning after reopening):** Hypothesis is that `ACTION_SET_TEXT` mutates the display buffer without driving Calculator's internal expression state. Cannot be confirmed without running on the physical OnePlus 12R. Phase 2.2 adds `enter_keypad_sequence` to drive native keypad buttons and explicitly check `state_persisted` after verification.
- **Root cause of intermittent 1,136-char ChatGPT composer `EMPTY_FIELD`:** Could be Compose focus loss, transient IME re-creation, or accessibility IPC timing after app switch. Bounded recovery + redacted telemetry added to diagnose and recover on-device.

## Performance Comparison Baseline

| Scenario | Before Phase 2.2 (`d29064b` / `5d930d1`) | Phase 2.2 Expected (unverified on device) |
| --- | --- | --- |
| Local `"Open Calculator"` | **1.17 s** (PASS, 0 AI cycles) | Preserved (~1 s, 0 AI cycles) |
| `"Open Settings and tell me what you see"` | **24.11 s** (3 AI cycles, PASS) | Comparable or fewer cycles (compact semantic preview) |
| `"Open Settings → Battery"` | **71.24 s** (8 steps, FAIL) | Fewer cycles via `scroll_and_click` + full viewport preview |
| `"Open Calculator & 256 × 48"` | **56.76 s** (8 cycles, PARTIAL/FAIL) | Fewer cycles via `BridgeAppResolver` + `enter_keypad_sequence` |
| T11 diagnostic round trip | **7.22 s** (PASS) | Preserved (fast-path untouched) |

## Phase 2.2 Required OnePlus 12R Physical Test Plan (A–H)

| Test | Command | Expected Outcome | Device Status |
| --- | --- | --- | --- |
| **A** | Open Calculator | Opens `com.oneplus.calculator` locally (~1 s, 0 AI cycles) | **NOT TESTED** |
| **B** | Open Calculator and calculate 256 multiplied by 48 | `12288` verified inside Calculator via native keypad; persists across switch | **NOT TESTED** |
| **C** | Open Chrome and search for the population of India | Search results verified; Chrome left in foreground | **NOT TESTED** |
| **D** | Open Settings and tell me what you see | Meaningful semantic description + audible TTS | **NOT TESTED** |
| **E** | Open Settings, go to Battery settings and tell me what you see | Actual Battery settings screen reached & described | **NOT TESTED** |
| **F** | Repeat ChatGPT T11 round-trip diagnostic | PASS, `COMPLETED, isStreaming=false, sawStream=true` | **NOT TESTED** |
| **G** | Repeat existing safe Tasks A–F | Accurate `steps` count and honest `verified`/`verification_stage` | **NOT TESTED** |
| **H** | Repeat multi-step task several times | Exposes/recovers intermittent `EMPTY_FIELD` via recovery attempts; no duplicates | **NOT TESTED** |

---

## Communication Tester (T01–T12)

| ID | Test Case | On-Device Status | Notes / Verification Target |
| --- | --- | --- | --- |
| **T01–T12** | Diagnostics & Round Trip | **PASS (`d29064b`) — retest F** | Streaming completion confirmed: `COMPLETED, isStreaming=false, sawStream=true` |

---

## Phase 2 / 2.1 Real-World Prototype Tasks (A–G)

| # | Task | On-Device Status | Implementation Notes |
| --- | --- | --- | --- |
| **A–F** | Safe single-step tasks | **Retest pending (Phase 2.2)** | Honest `VerificationStage` + `TaskSessionManager` step count + `failActive()` |
| **G** | Multi-step AI loop (≥2 cycles) | **PASS (`5d930d1`) — retest pending (Phase 2.2)** | 3 AI cycles, 21.785 s, 4,277 chars exact match, `steps=3`, `verified=true` |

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


## Phase 2.2 Confirmed Physical Results (OnePlus 12R, Android 16, commit `9d98ecc`)

| Test | Physical Result | Duration | Notes |
|---|---|---|---|
| Local Open Calculator | PASS | 12.85 s | Perf regression caused by pre/post Shizuku UI dumps (fixed in Phase 2.3) |
| Calculator 256 × 48 | PASS | 28.656 s | Displayed `12,288`, `result_verified=true`, `state_persisted=true` |
| Chrome Google Search | PASS | 23.582 s | Query and foreground verified |
| Settings screen reading | PASS | 25.085 s | 17 semantic elements, TTS active speaking verified |
| Battery settings navigation | Partial | 70.473 s | Opened `com.oplus.battery`; failed `TARGET_RESTORE_FAILED` (fixed in Phase 2.3) |
| T11 Auto Round Trip | PASS | 6.446 s | `COMPLETED`, `isStreaming=false`, `sawStream=true`, valid `LUIMAS_V1` |
| Safe Task A (1st / 2nd) | FAIL / PASS | 26.943 s / 12.405 s | 1st observed `com.android.launcher` (launcher tolerance added in Phase 2.3) |
| Safe Task B | PASS | 7.768 s | Verified |
| Safe Task C | Pending | — | Final result unavailable |

All 14 observed ChatGPT prompt insertions and sends succeeded with zero AI correction retries.

## Phase 2.3–3.1 Physical Device Acceptance Plan (A–S)

> Every item below is **NOT TESTED** on the physical OnePlus 12R yet.

| ID | Test Case | Physical Status |
|---|---|---|
| A | Open Calculator locally (target ~0.5–2 s warm, no Shizuku UI dump) | NOT TESTED |
| B | Calculate 256 × 48 locally and verify `12,288` | NOT TESTED |
| C | Open Chrome and search for the population of India | NOT TESTED |
| D | Open Settings and describe the actual visible screen | NOT TESTED |
| E | Open Battery settings, track `com.oplus.battery`, read & speak battery info | NOT TESTED |
| F | Battery percentage without opening any external AI app | NOT TESTED |
| G | Battery temperature via native API / Terminal preset | NOT TESTED |
| H | Available RAM and storage via native API | NOT TESTED |
| I | T11 ChatGPT Auto Round Trip regression | NOT TESTED |
| J | Safe Tasks A–F with accurate step accounting | NOT TESTED |
| K | FreeAi Termux worker connection and health check | NOT TESTED |
| L | FreeAi `LUIMAS_V1` JSON round trip | NOT TESTED |
| M | FreeAi-assisted complex task while target app stays in foreground | NOT TESTED |
| N | FreeAi timeout and authorized ChatGPT fallback | NOT TESTED |
| O | Cancellation during AI processing | NOT TESTED |
| P | Repeated tasks without duplicate execution | NOT TESTED |
| Q | Original Luimas voice assistant & provider settings regression | NOT TESTED |
| R | Cold-start and warm-start performance comparison | NOT TESTED |
| S | Android process restart and worker reconnection behavior | NOT TESTED |


## Phase 3.1 Hotfix Confirmed Physical Evidence (OnePlus 12R, commit `ad12e2e`)

- FreeAi Background: **37/37** observed requests returned successfully; zero unexpected ChatGPT requests or fallbacks.
- Local app opening: **825 ms**; Local Chrome search: **1,058 ms**; Local Calculator (`256 * 48`): **3,866 ms**.
- Individual battery/RAM/storage/Android version queries: **~80–150 ms** with confirmed spoken output.
- FreeAi Settings read: **7,299 ms**; FreeAi Calculator: **16,062 ms**; FreeAi Chrome search: **21,794 ms**.
- Issues confirmed and addressed in Phase 3.2:
  1. Multi-intent query dropped RAM/storage/Android version and reported `COMPLETED` in ~117 ms.
  2. `"Calculate 256 multiplied by 48 and tell me the answer."` failed `LOCAL_ONLY_NO_AI`.
  3. Battery settings navigation failed after Settings search because the editable search box matched `target_text="Battery"`.
  4. `TaskSessionManager` reported `0 steps` while UI reported `Step=1` for local info queries.

## Phase 3.2 Physical Device Regression Checklist (Pending)

> Status: **NOT TESTED** on physical OnePlus 12R yet.

1. `"Tell me my current battery percentage, available RAM, free storage space, and Android version."` → all 4 returned & spoken, `COMPLETED`, `Step=4`, `aiCycles=0`.
2. `"Tell me my battery percentage and summarize my latest email."` in `LOCAL_ONLY` → `PARTIALLY_COMPLETED`, battery returned, email clause marked unresolved, `0` AI calls.
3. `"Calculate 256 multiplied by 48 and tell me the answer."` in `LOCAL_ONLY` → `12288` locally spoken **without** opening Calculator.
4. `"Open Calculator and calculate 256 * 48"` → Calculator opens, native keypad verifies `12288`.
5. Bengali / Hindi math (`"২৫৬ গুণ ৪৮"`, `"२५६ गुणा ४८"`) → `12288` locally.
6. `"Open Battery settings and tell me my battery percentage."` → Battery page (`com.oplus.battery`) actually opened & verified **plus** battery % reported; if page fails, reports `PARTIALLY_COMPLETED` (not `COMPLETED`).
7. Confirm **ActionDiag** logs appear in Diagnostic Logs with `sess=`, `action=`, `backend=`, `verify=`, `prog=`, `budget=`, and **zero** bearer tokens.
8. Confirm `FREEAI_BACKGROUND` never opens ChatGPT and original Luimas Home Screen voice/chat remains intact.
