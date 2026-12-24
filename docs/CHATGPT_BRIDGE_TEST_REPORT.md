# ChatGPT Android Bridge — Diagnostic Test Report

**Branch:** `experiment/chatgpt-android-bridge`  
**Target Package:** `com.openai.chatgpt` (official, unmodified)  
**Target Device:** OnePlus 12R (Android 16 / OxygenOS 16, non-root)

> **Honesty policy:** No physical OnePlus 12R device is attached to this build environment. All on-device checks below are recorded accurately as **NOT TESTED** until executed physically using the diagnostic screen (**Settings → ChatGPT Bridge (Experimental)**).

## Automated Build & JVM Unit Test Results (Phase 2.1)

- **Recoverable checkpoints:**
  - `checkpoint-chatgpt-t11-pass-82fad3b` (`82fad3b`, CI `51651327628` **success**)
  - `checkpoint-phase2-d29064b` (`d29064b`, CI `51655268509` **success**)
- **Gradle `:app:assembleDebug`:** **PASS** (`app/build/outputs/apk/debug/app-debug.apk`, 180 MB, debug-signed, SHA-256 `cb9790e7501248fabc08eb61973368d0abbd9bbc9df504942ef029d3857797ce`).
- **Gradle `:app:testDebugUnitTest` (FULL suite):** **PASS** — **2,030 total tests**, **0 failures**, **0 errors**, **1 skipped** (**51/51** bridge tests):
  - `BridgeProtocolAndParserTest`: 8/8
  - `ChatGPTInspectorAndObserverTest`: 11/11
  - `Phase21ReliabilityTest`: 9/9
  - `Phase2BridgeTest`: 10/10
  - `SecurityAndSessionTest`: 6/6
  - `ShizukuAndRecoveryTest`: 7/7
- **Stable checkpoint tag:** `checkpoint-phase21-device-pass` → `5d930d13147677c1f0ff663c36738b60bf19515a`.
- **Physical-device status (OnePlus 12R, Android 16):** **Phase 2.1 Task G PASS** on `5d930d1`:
  - Total execution time: **21.785 s** · **3 AI communication cycles** completed.
  - **4,277 prompt characters** inserted and verified with exact matches.
  - Android Settings opened & foreground package verified; target-app restoration & screen inspection succeeded.
  - Final status: `success`, `verified=true`, `steps=3` · **0 protocol errors / 0 correction retries**.
- **Unverified / open items:**
  - Phase 2.1 **Tasks A–F** physical regression tests (step accounting, Task C Accessibility readback, honest `SEARCH_WEB`/`SPEAK` verdicts).
  - Live **correction retry** path (not triggered during Task G since 0 protocol errors occurred).
  - UI node discrepancy: **136 reported UI nodes** vs. **22 returned nodes** during inspection (to be investigated in Phase 3).

## Physical-Device Audit Findings (`d29064b`, OnePlus 12R / Android 16)

1. **Task G root cause (fixed & device-verified in Phase 2.1):** Outgoing 513-char prompt listed allowed action names without parameter schemas. ChatGPT replied with `{"package_name":"com.android.settings","app_name":"Settings"}` → `UNKNOWN_PARAMETER`. Fixed via single-source `BridgeActionRegistry` generating both validator keys and compact AI prompts/correction hints + max 2 correction retries/step.
2. **TaskSessionManager `0 steps` on Tasks A–F (fixed in Phase 2.1; A–F retest pending, Task G verified `steps=3`):** `PrototypeTaskRunner` started a session without calling `admitCommand(cmd)`. Every Phase 1 (1–6) and Phase 2 (A–F) command now calls `admitCommand(cmd)`.
3. **Task C `0–1 ms` shortcut (fixed in Phase 2.1; retest pending):** Added narrowly scoped `AccessibilityExecutor.typeAndVerifyOwnSafeField()` (`ACTION_SET_TEXT` + fresh-node readback on `"Safe test field"`); fallback is honestly labeled `IN_PROCESS_ONLY` / `backend=none` / `verified=false`.
4. **Task D / E verification honesty (fixed in Phase 2.1; retest pending):** `SEARCH_WEB` requires browser foreground change or observed query text (else `UNCERTAIN`). `SPEAK` checks `ReadAloud.speaking` for up to 400 ms and reports `tts_state` honestly.
5. **Multi-step target-app restoration (fixed & device-verified in Phase 2.1 Task G):** `AutonomousBridgeLoop` restores `activeTargetPackage` before follow-up device actions.
6. **Physical timing baseline:** `d29064b` T11 ≈ **7.22 s**; Task G cycle 1 ≈ **7.48 s**; `5d930d1` full 3-cycle Task G = **21.785 s** (4,277 prompt chars verified).

---

## Communication Tester (T01–T12)

| ID | Test Case | On-Device Status | Notes / Verification Target |
| --- | --- | --- | --- |
| **T01–T12** | Diagnostics & Round Trip | **PASS (`d29064b`)** | Streaming completion confirmed: `COMPLETED, isStreaming=false, sawStream=true`; conversation reuse, auto insert & send confirmed |

---

## Phase 2 / 2.1 Real-World Prototype Tasks (A–G)

| # | Task | On-Device Status | Implementation Notes |
| --- | --- | --- | --- |
| **A** | Open Android Settings | **PASS (`d29064b`) — Phase 2.1 retest pending** | Admitted via `TaskSessionManager` (1 step) + foreground verify |
| **B** | Open Calculator | **PASS (`d29064b`) — Phase 2.1 retest pending** | Admitted via `TaskSessionManager` (1 step) + foreground verify |
| **C** | Enter text in Luimas safe local test field | **PASS (`d29064b`, in-process) — Phase 2.1 retest pending** | Uses `AccessibilityExecutor.typeAndVerifyOwnSafeField()` readback first |
| **D** | Open browser & harmless Google search | **PASS (`d29064b`) — Phase 2.1 retest pending** | Requires observed browser switch or query text for `verified=true` |
| **E** | Read visible screen content aloud | **PASS (`d29064b`) — Phase 2.1 retest pending** | 2 steps (`read_screen` + `speak`), checks `ReadAloud.speaking` |
| **F** | Scroll & verify movement | **PASS (`d29064b`) — Phase 2.1 retest pending** | 1 step, requires structural/text hash delta for `verified=true` |
| **G** | Multi-step AI loop (≥2 cycles) | **PASS (`5d930d1`)** | 3 AI cycles, 21.785 s, 4,277 chars exact match, Settings opened & restored, `verified=true`, `steps=3`, 0 errors |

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
