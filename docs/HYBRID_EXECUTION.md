# Hybrid Execution Engine (Phase 2.3 & Phase 2.4)

## Architecture Overview

Luimas's experimental bridge routes tasks across five independent backends, choosing the fastest, safest deterministic backend before escalating to any external AI provider:

1. **Native Android API** (`NativeDeviceInfoBackend.kt`) — zero AI cycles, zero UI dumps:
   - `get_battery_info` (percentage, charging, plugged source, temperature °C, health, voltage)
   - `get_memory_info` (total/available/used MB, low-memory flag)
   - `get_storage_info` (total/available/used GB via `StatFs`)
   - `get_device_info` (manufacturer, model, device, Android release, API level)
   - `get_network_info` (connected, transport, internet/validated flags)
   - `resolve_installed_app` (case-insensitive label/alias resolution via `BridgeAppResolver`)
2. **Accessibility Service** (`AccessibilityExecutor.kt` + `TargetNavigationTracker.kt`) — primary UI automation & dynamic cross-package tracking (e.g., `com.android.settings` → `com.oplus.battery`).
3. **Shizuku Shell (Allowlisted UID 2000)** (`StructuredShellBackend.kt` + `ShizukuCommandValidator.kt`) — typed read-only shell capabilities (`dumpsys battery`, `cat /proc/meminfo`, `df -h`, `pm list packages [-3|-s]`, `dumpsys activity activities`, `getprop ro.build.version.release|ro.product.model`, `ip addr`).
4. **Termux (Optional)** — isolated host for the user-authorized FreeAi loopback worker (see [FREEAI_SETUP.md](FREEAI_SETUP.md)).
5. **AI Planning** — ChatGPT Android Bridge (or optional FreeAi worker) only for ambiguous/complex tasks.

## Terminal Security Model

- **No arbitrary AI-generated shell execution.** `ShizukuCommandValidator` enforces exact `argv` matching client-side AND inside `ShizukuShellService`.
- Disallowed: `sh -c`, shell metacharacters (`;&|$<>\n\r`), unlisted `getprop` keys (e.g. `ro.serialno`), arbitrary `cat` paths, package install/uninstall, `rm`, and `dumpsys battery set`.
- Output is capped (`DEFAULT_MAX_OUTPUT_CHARS = 16_384`), redacted with `BridgeEventLog.redact()`, and labeled `shizuku_shell_untrusted_data` so shell output is never treated as executable instructions.

## Deterministic Local Fast-Paths (`HybridExecutionRouter`)

- Device info questions ("What is my battery percentage?", "Is my phone charging?", "How much RAM/storage is available?", "Which Android version am I using?") → **0 AI cycles, 0 UI dumps**.
- `"Open Calculator"` → resolved installed package, Accessibility-first launch (no pre-launch Shizuku UI dump!).
- `"Open Calculator and calculate 256 multiplied by 48"` → safe recursive-descent arithmetic parser (NO `eval`) + native keypad verification.
- `"Open Chrome and search for ..."` → verified browser search intent.
- `"Open Battery settings and tell me my battery percentage"` → opens Settings, tracks delegated OEM package (e.g. `com.oplus.battery`), reads battery via native API, and explicitly reports `battery data source: native_android_api, not screen OCR`.

## Dynamic Target Tracking & Shizuku Perf Fixes (Phase 2.3)

- `TargetNavigationTracker` classifies transitions as `SAME_TARGET`, `AUTHORIZED_DELEGATION`, `IGNORED_OVERLAY_OR_AI`, or `UNEXPECTED_PACKAGE`.
- Non-launcher delegated activities (like `com.oplus.battery`) are restored via Shizuku `am start -n <pkg>/<act>` when `getLaunchIntentForPackage` returns `null`, falling back to the parent target (`com.android.settings`).
- `BridgeActionExecutor` removes `OPEN_APP` / `SEARCH_WEB` from pre-action snapshot capture, adds a 450 ms snapshot cache (invalidated on mutating actions), and never falls back to Shizuku `uiautomator dump` when `ownAppInFront == true` or `allowShizukuFallback == false`.
- `ShizukuExecutor.dumpUiXml()` now tries `uiautomator dump --compressed /data/local/tmp/luimas_ui.xml` first instead of wasting ~4 s on `/dev/tty`.


## Phase 3.2 — Multi-Intent Planning, Multilingual Math & Navigation Reliability

- **Pre-Phase-3.2 rollback tag:** `checkpoint-pre-phase32-ad12e2e`
- **Multi-intent planner (`MultiIntentPlanner.kt`):**
  - Replaces single first-match local routing with structured typed `SubIntent` extraction (`DeviceInfoQuery`, `OpenSettings`, `OpenApp`, `Calculate`, `WebSearch`, `SimpleControl`, `Unresolved`).
  - Fixes `"Tell me my current battery percentage, available RAM, free storage space, and Android version."` — runs all 4 independent read-only native queries concurrently via `coroutineScope`/`async`, aggregates in order, speaks combined result once, and emits honest `ActionDiagnosticRecord` logs.
  - Preserves unmatched clauses as `SubIntent.Unresolved` instead of silently dropping them; mixed commands execute local parts once and escalate only unresolved portions (or report `PARTIALLY_COMPLETED` in `LOCAL_ONLY`).
- **Multilingual safe arithmetic (`MultilingualArithmetic`):**
  - English (`plus`, `minus`, `multiplied by`, `times`, `into`, `divided by`, `over`, spoken number words), Bengali (`যোগ`, `বিয়োগ`, `গুণ`, `ভাগ`, digits `০–৯`), Hindi (`जोड़`, `घटा`, `गुणा`, `भाग`, digits `०–९`), symbols, decimals, parentheses, negatives, precedence.
  - Answer-only math calculates locally without opening Calculator; explicit `"Open Calculator and calculate ..."` uses the verified native keypad path.
- **Honest completion & step accounting:**
  - Adds `AutonomousLoopState.PARTIALLY_COMPLETED` and subgoal counters (`requested`, `recognized`, `completed`, `verified`, `failed`, `unresolved`).
  - Every executed local intent calls `TaskSessionManager.admitCommand(...)` so session step counts match UI `Step=N`.
- **Settings / Battery navigation fix:**
  - Adds `BridgeActionExecutor.openSettingsDestination(...)` using standard Android Settings intents (`ACTION_POWER_USAGE_SUMMARY`, etc.) with OEM delegation support (`com.oplus.battery`) and Accessibility fallback.
  - Fixes `SemanticScreenBuilder.findSemanticNode()` to prefer non-editable clickable result rows over an editable search box whose text matches the query.
  - Adds `awaitSearchResultsReady()` bounded event-driven wait after typing into search inputs.
- **Clock-invariant progress & diagnostics (`ActionLevelLog.kt`, `AdaptiveBudget.kt`):**
  - `ProgressClassifier` strips volatile clock/percentage strings so status-bar churn never counts as progress.
  - `AdaptiveBudget` tracks `lastExtensionReason` and clarifies soft-limit vs hard-limit vs no-progress stops.
  - Privacy-safe `ActionDiagnosticRecord` logs every local and AI action (zero bearer tokens or secrets).

## Phase 3.3 — Action Stabilization, Rebuilt Scroll Controller & Calculator Hardening

- **Pre-Phase-3.3 rollback tag:** `checkpoint-pre-phase33` → `f22fbe6`.
- **Shared Action Stabilization (`BridgeEventBus.kt`):** Navigation and scroll actions await event-driven quiet windows before post-action capture, preventing premature capture or early switching back to ChatGPT before animations finish.
- **Rebuilt Scroll Controller (`ScrollController.kt`):**
  - Selects visible, uncovered, axis-matching scrollable containers (nested horizontal vs vertical scrollables).
  - Normal (`340 ms`) and slow (`720 ms`) viewport-relative swipes (~65% usable height, safe margins).
  - Restricted Shizuku `input swipe` fallback only when Accessibility reports `NO_MOVEMENT`/`SCROLL_FAILED`.
  - Never reports `BOUNDARY_REACHED` from a single unchanged snapshot while `scroll_more=true`; requires `!canScrollMore` OR two consecutive `NO_MOVEMENT` attempts.
  - Executes repeated scroll goals (e.g., `"Open Settings and scroll down 5 times slowly. Do not click anything."`) in one bounded local sequence (`1..10`) without five AI round trips.
- **Loop detection & progress fix (`TaskSessionManager.kt`, `AutonomousBridgeLoop.kt`):**
  - Passes `screenHash` and `allowIntentionalRepeat` into `admitCommand(...)` so intentional multi-scrolls and keypad digits are never rejected with `LOOP_DETECTED`.
  - Tracks `previousTargetPackage` across AI turns, fixing false `FOREGROUND_CHANGED(null -> com.android.settings)` and preventing budget extensions on same-target restoration.
- **Calculator keypad hardening (`BridgeActionExecutor.kt`, `KeypadPlanner.kt`):**
  - Always passes `allowCache = false` on Calculator captures, awaits ≥10 keypad buttons after `CLEAR`/target restore (`awaitCalculatorKeypadReady`), falls back to Shizuku XML when Accessibility returns a partial keypad, and reuses pre-existing exact expression+result state without needless clearing.
- **Deterministic Settings navigation:** Adds `open_settings(destination)` using standard Android Settings intents with OEM delegation (`com.oplus.battery`) and complete node telemetry on fallback.
- **Honest diagnostic telemetry (`ActionLevelLog.kt`):** Fixes `sem=0` (parses numeric JSON primitives), `actMs=0` (`MonotonicClock`), `backend=none` (uses `source`), separates `perTurnAiMs` vs `cumulativeAiMs`, and records `windowId`, `rawNodes`, `visibleNodes`, `gestureMs`, `stabilizeMs`, `verifyMs`, and `requestedCount`/`completedCount`.
