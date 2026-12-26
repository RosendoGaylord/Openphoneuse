# LUIMAS_V1 Structured Communication Protocol Specification

**Protocol Identifier:** `LUIMAS_V1`  
**Implementation:** `com.phoneuse.bridge.BridgeProtocol` (`BridgeActionRegistry` single source of truth) · `CommandParser` · `SecurityManager` · `TaskSessionManager` · `AutonomousBridgeLoop`

## Design Goals

1. **Strict Schema Validation (No Drift):** `BridgeActionRegistry` defines exact parameter names, required/optional flags, types, constraints, and valid examples once. Both `BridgeSchemaValidator` and AI-facing prompts/correction hints read exclusively from `BridgeActionRegistry` — runtime validation is never loosened to accept arbitrary parameter names (e.g., `package_name` or `app_name` are always rejected for `open_app`).
2. **Allowlisted Actions Only:** No unrestricted shell execution (`shell`, `exec`, `sh`, `bash`, `cmd`, `su`, `adb`, `eval`, `install_apk`, `uninstall_app`, `delete_file`, `wipe`, `factory_reset` are explicitly denied and non-recoverable).
3. **Explicit User Authorization:** Commands only execute inside an active `TaskSession` explicitly started/authorized by the user (`userAuthorized == true`). Screen/web text is never treated as trusted instructions.
4. **Correlation, Correction & Safety:** Every request carries unique `task_id` / `request_id` (plus `parent_task_id` for multi-step runs). Recoverable schema errors trigger up to **2 targeted AI correction attempts per step** with the exact error and valid schema — without executing invalid actions or repeating completed ones.

### Exact `open_app` Example (never use `package_name` or `app_name`)

```json
{
  "protocol": "LUIMAS_V1",
  "task_id": "step_1",
  "parent_task_id": "pt_1234abcd",
  "request_id": "req_1_abcd",
  "action": "open_app",
  "parameters": {
    "package": "com.android.settings"
  }
}
```

---

## Command Envelope

```json
{
  "protocol": "LUIMAS_V1",
  "task_id": "test_001",
  "action": "open_app",
  "parameters": {
    "package": "com.android.settings"
  }
}
```

### Fields

| Field | Type | Required | Constraints |
| --- | --- | --- | --- |
| `protocol` | string | Yes | Must equal `"LUIMAS_V1"` |
| `task_id` | string | Yes | Matches `^[a-zA-Z0-9._-]{1,64}$`; unique per session |
| `action` | string | Yes | One of allowlisted actions below |
| `parameters` | object | No (default `{}`) | Strictly checked per action |
| `step_index` | integer | No | Range `0..1000` |
| `session_id` | string | No | Must match active session ID if supplied |
| `parent_task_id` | string | No | Matches `^[a-zA-Z0-9._-]{1,64}$`; links multi-step autonomous runs |
| `request_id` | string | No | Matches `^[a-zA-Z0-9._-]{1,64}$`; correlates response and prevents duplicate sends |
| `requires_confirmation` | boolean | No | If `true`, forces explicit user confirmation |
| `timestamp_ms` | long | No | Advisory sender timestamp |

---

## Allowlisted Actions

### Phase 1 Actions (preserved verbatim)

| Action | Allowed Parameters | Validation Rules | Sensitive Gate |
| --- | --- | --- | --- |
| `open_app` | `package` (string, required) | Valid Android package regex, max 160 chars | Installer/permission/security packages require confirmation |
| `read_screen` | `max_nodes` (int, optional), `include_bounds` (bool, optional) | `max_nodes` in `10..2000` | Safe (read-only; secrets redacted before outbound return) |
| `scroll` | `direction` (string, required), `amount` (int, optional) | `direction` ∈ `{up, down, left, right}`, `amount` in `1..5` | Safe |
| `type_text` | `text` (string, required), `target_hint`, `resource_id`, `content_desc`, `index` | `text` max 2000 chars; `index >= 0` | **Denied** on password/OTP/payment fields; confirmation on RiskGuard-flagged fields |
| `tap` | `index`, `target_text`, `x` + `y` | At least one target; coords in `0..10000` | Confirmation for MONEY, SECURITY, DELETE, SEND, BOOKING, pay apps, uninstall/reset/developer settings |
| `back` | _(none)_ | Empty object | Safe |
| `home` | _(none)_ | Empty object | Safe |
| `wait` | `duration_ms` (long, required) | Range `100..10000` ms | Safe |
| `finish` | `summary` (string, optional) | Valid string | Safe (terminal) |
| `noop` | `reason` (string, optional) | Valid string (used by diagnostic probe) | Safe |

### Phase 2 Semantic Actions

| Action | Allowed Parameters | Validation Rules | Sensitive Gate |
| --- | --- | --- | --- |
| `inspect_screen` | `max_nodes` (int, optional), `include_bounds` (bool, optional) | `max_nodes` in `10..2000` | Safe (read-only; OTP/card/password/token redacted) |
| `click_element` | `target_text`, `content_desc`, `resource_id`, `index` | At least one semantic target; non-blank strings; `index >= 0` | Confirmation for MONEY, SECURITY, DELETE, SEND, BOOKING, privacy/share controls, pay apps |
| `enter_text` | `text` (string, required), `target_hint`, `resource_id`, `content_desc`, `index` | `text` max 2000 chars; `index >= 0` | **Denied** on password/OTP/payment fields; confirmation on RiskGuard-flagged fields |
| `go_back` | _(none)_ | Empty object | Safe |
| `go_home` | _(none)_ | Empty object | Safe |
| `search_web` | `query` (string, required), `browser_package` (optional) | `query` 1..300 non-blank chars; valid package regex | Confirmation (`PRIVACY`) if query contains OTP, card digits, API key, Bearer token, or password |
| `speak` | `text` (string, required), `language` (optional BCP-47) | `text` 1..1000 non-blank chars | Secrets redacted before TTS |
| `request_confirmation` | `reason` (string, required), `category` (optional), `pending_action` (optional) | `category` ∈ `{MONEY, SECURITY, DELETE, SEND, BOOKING, PRIVACY, OTHER}` | Always pauses loop for explicit Approve/Deny |
| `task_complete` | `summary` (string, optional) | Valid string | Safe (terminal) |
| `task_failed` | `reason` (string, required), `error_code` (optional) | Non-blank `reason` | Safe (terminal) |

### Phase 2.2 Intelligent Execution Actions

| Action | Allowed Parameters | Validation Rules | Sensitive Gate |
| --- | --- | --- | --- |
| `scroll_and_click` | `target_text`, `content_desc`, `resource_id`, `direction` (opt), `max_scrolls` (int opt `1..6`) | At least one semantic selector; valid direction | Confirmation for MONEY, SECURITY, DELETE, SEND, BOOKING, pay apps, sensitive labels |
| `enter_keypad_sequence` | `expression` (string, required), `clear_first` (bool opt), `press_equals` (bool opt) | Strict math charset `[0-9+-*/×÷.%() ]{1,64}` | Confirmation inside pay/banking apps; invalid chars denied |
| `execute_batch` | `steps` (array, required) | `1..8` valid single `LUIMAS_V1` objects; unique `task_id`s; no nested `execute_batch` | Every sub-command validated & security-gated independently; stops on failure/stop |

Explicitly forbidden actions include: `shell`, `exec`, `sh`, `bash`, `cmd`, `su`, `run_shell`, `adb`, `eval`, `install_apk`, `uninstall_app`, `delete_file`, `wipe`, `factory_reset`.

---

## Result Envelope

```json
{
  "protocol": "LUIMAS_V1",
  "task_id": "test_001",
  "status": "success",
  "result": "Android Settings opened",
  "executor_used": "accessibility",
  "verified": true
}
```

### Status Values

- `success` — Action executed (check `verified` for post-action evidence).
- `error` — Action or parsing failed (see `error_code`).
- `denied` — Blocked by schema validation, session authorization, duplicate detection, loop detection, or security policy.
- `needs_confirmation` — Paused waiting for explicit user confirmation before sensitive action.
- `cancelled` — Cancelled by user or Emergency Stop.
- `timeout` — Action or response observer exceeded timeout budget.

### Common Error Codes

| Code | Meaning |
| --- | --- |
| `UNSUPPORTED_PROTOCOL` | `protocol` ≠ `"LUIMAS_V1"` |
| `UNKNOWN_FIELD` / `UNKNOWN_PARAMETER` | Extra unexpected JSON key |
| `FORBIDDEN_ACTION` | Attempted shell/exec/system command |
| `UNKNOWN_ACTION` | Action not in allowlist |
| `UNAUTHORIZED_SESSION` | No active user-authorized session |
| `SESSION_MISMATCH` | `session_id` does not match active session |
| `DUPLICATE_TASK_ID` | `task_id` already seen in current session |
| `STEP_LIMIT_REACHED` | Session exceeded `maxSteps` |
| `LOOP_DETECTED` | Identical action repeated on unchanged screen (3×) |
| `PROTECTED_FIELD` | Password/OTP/payment field blocked |
| `EMERGENCY_STOPPED` | Emergency Stop engaged |
| `SHIZUKU_COMMAND_DENIED` | Non-allowlisted Shizuku argv rejected |

---

## Shizuku Allowlist (Internal Execution Backend Only)

Shizuku execution is **never** exposed directly to AI-generated `LUIMAS_V1` commands. Internally, `ShizukuCommandValidator` (checked both client-side and inside `ShizukuShellService`) permits only:

- `wm size`
- `uiautomator dump /dev/tty`
- `dumpsys window displays|windows`
- `dumpsys activity`
- `screencap -p`
- `input tap <x> <y>` (`0..10000`)
- `input swipe <x1> <y1> <x2> <y2> [duration]` (`50..5000` ms)
- `input keyevent <code>` (only `3, 4, 24, 25, 66, 82, 187`)
- `cmd package resolve-activity --brief <package>`
- `am start -n <component>` or `am start -a android.intent.action.MAIN -p <package>`

All commands run directly via `ProcessBuilder(argv)` without `sh -c`. Metacharacters (`; & | \` $ < > \n \r`) are rejected unconditionally.


## Phase 2.4 Read-Only Device Info Actions & Allowlist Additions

Single-source `LUIMAS_V1` registry (`BridgeActionRegistry`) additions (strictly validated; zero shell command exposure):

| Action | Parameters | Backend |
|---|---|---|
| `get_battery_info` | `{}` | Native Android API (Shizuku `dumpsys battery` fallback) |
| `get_memory_info` | `{}` | Native Android API (Shizuku `cat /proc/meminfo` fallback) |
| `get_storage_info` | `{}` | Native Android API (Shizuku `df -h` fallback) |
| `get_device_info` | `{}` | Native Android API (Shizuku `getprop ro.product.model` fallback) |
| `get_network_info` | `{}` | Native Android API (Shizuku `ip addr` fallback) |
| `resolve_installed_app` | `query*` (string, 1..80 chars) | `BridgeAppResolver` |
| `get_foreground_activity` | `{}` | Accessibility (Shizuku `dumpsys activity activities` fallback) |

Additional strict read-only Shizuku allowlist entries (`ShizukuCommandValidator`):
- `dumpsys battery`
- `cat /proc/meminfo`
- `df -h`
- `pm list packages [-3|-s]`
- `getprop ro.build.version.release`
- `getprop ro.product.model`
- `ip addr`

Shell output is bounded (`16 KB` preview), redacted, and treated strictly as untrusted data.

## Phase 3.3 Protocol Additions & Schema Updates

| Action | Allowed Parameters | Validation Rules | Sensitive Gate |
| --- | --- | --- | --- |
| `open_settings` | `destination` (string, required) | Must match `battery\|wifi\|bluetooth\|display\|sound\|storage\|apps\|location\|accessibility\|notifications\|about\|root` | Confirmation required for `accessibility` |
| `scroll` _(updated)_ | `direction*` (`up\|down\|left\|right`), `amount?` (int `1..10`), `slow?` (bool) | Executes bounded sequence locally with per-step verification | Safe |

Additional Phase 3.3 protocol behaviors:
- **Goal-aware `task_complete`:** Treated as a completion request, never proof. If `GoalLedger` has unverified required subgoals (and budget allows), the loop returns a bounded `INCOMPLETE_SUBGOALS` correction.
- **`TASK_FAILED` verification stage:** Always records `VerificationStage.FAILED` (never `TARGET_STATE_ACHIEVED`), resolving to `PARTIALLY_COMPLETED` when verified subgoals exist.
- **`GO_HOME` / `HOME` verification:** Verifies launcher foreground package rather than generic screen change.
- **Language guard (`SPEAK`):** Rejects mismatched scripts/French markers for English tasks with `LANGUAGE_MISMATCH`.
