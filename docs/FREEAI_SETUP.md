# FreeAi Background Worker Setup Guide (Phase 3.0)

> **Status:** Source bundle implemented and tested in Node.js (`9/9` mocked tests PASS) and JVM (`Phase30FreeAiTest`). **NOT TESTED** against a live Termux Chromium installation or live `https://www.yiaho.com` session on a physical device yet.

## Privacy & Service Disclosure

- Even though the FreeAi worker runs locally in Termux on your phone, prompts are transmitted over the internet to **`https://www.yiaho.com`** (a third-party website).
- Model names (`deepseek`, `gpt5`, `luna`, `grok`, etc.) are **website labels**, not independently verified official OpenAI, DeepSeek, or xAI APIs.
- Sensitive tasks (passwords, OTPs, banking, UPI, keys, etc.) are **never silently routed** to FreeAi in `INTELLIGENT_AUTO` mode.
- Luimas redacts OTPs, API keys, passwords, and card-like digits via `SecurityManager.redactSensitiveScreenText()` before sending any prompt.

## Non-Destructive Architecture

- `freeai-worker/original/` preserves the user's exact uploaded `yiaho-cli.js`, `models.json`, `package.json`, and `package-lock.json`.
- `freeai-worker/lib/yiaho-core.js` extracts reusable logic and fixes:
  1. Registers the response observer **before** submitting the prompt (fixes fast-response race).
  2. Tightens MWAI endpoint matching (`isRelevantMwaiEndpoint`) so unrelated WordPress POST responses are ignored.
  3. Adds streaming-indicator awareness in DOM fallback polling.
  4. Replaces error strings with structured error objects (`{ ok: false, errorCode, message, status, retryable }`).
  5. Adds bounded HTTP 429 retry backoff (respecting limits; never bypassing rate limits or CAPTCHAs).
  6. Restricts navigation strictly to `https://www.yiaho.com` origin.
  7. Uses a PID lockfile + isolated `chrome-profile-worker/` so the user's original `chrome-profile/` is never locked or corrupted.
- `freeai-worker/yiaho-cli.js` preserves all original interactive commands (`*switch`, `*models`, `*url`, `*refresh`, `exit`).

## Termux Setup Steps (Phone)

1. Copy the `freeai-worker/` folder from the repo to your Termux home directory (e.g. `~/luimas-freeai-bundle/`).
2. Run the non-destructive installer (leaves `~/yiaho-cli/` and its `chrome-profile/` completely untouched):
   ```bash
   bash ~/luimas-freeai-bundle/install-termux.sh
   ```
3. Start the loopback worker:
   ```bash
   cd ~/luimas-freeai-worker && node freeai-worker.js
   ```
   It binds strictly to **`127.0.0.1:17841`** (never LAN or internet) and generates a `0600` Bearer token at `~/luimas-freeai-worker/.freeai-token` (never printed to logs).
4. Read your token once:
   ```bash
   cat ~/luimas-freeai-worker/.freeai-token
   ```
5. In Luimas → **Settings → ChatGPT Bridge (Experimental) → AI Provider Routing & FreeAi (Optional)**:
   - Read and toggle **Acknowledge third-party privacy notice**.
   - Toggle **Enable FreeAi background provider**.
   - Paste the Bearer token and verify port `17841`.
   - Tap **Test Connection**, then **Test JSON Round Trip**.

## Worker Endpoints (All require `Authorization: Bearer <token>`)

| Method | Path | Purpose |
|---|---|---|
| `GET` | `/health` | Readiness, browser state, busy flag, active model |
| `GET` | `/status` | Detailed status, last latency, last structured error |
| `GET` | `/models` | Configured Yiaho model list |
| `POST` | `/model` | Switch active model when idle |
| `POST` | `/generate` | Serialized prompt generation with `request_id` deduplication |
| `POST` | `/cancel` | Cancel active in-flight generation |
| `POST` | `/shutdown` | Cleanly close browser, release lock, stop server |

No `/exec`, JS eval, or arbitrary URL endpoints exist.
