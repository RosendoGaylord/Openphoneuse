# AI Provider Routing & Observability (Phase 3.1)

Luimas maintains **three completely independent AI systems**:

1. **Original Luimas System** — Home Screen chat/voice, ChatGPT Subscription auth, OpenAI/Claude/Gemini/Grok/Other providers, `AgentLoop`, memory, and main settings. **Untouched.**
2. **Experimental ChatGPT Android Bridge** — Official `com.openai.chatgpt` app via Accessibility + optional Shizuku + `LUIMAS_V1`.
3. **FreeAi Background Provider (Optional)** — User-authorized Termux loopback worker talking to `https://www.yiaho.com`.

## Execution Modes (`AiProviderRouter`)

| Mode | Behavior | Silent Provider Switch? |
|---|---|---|
| `LOCAL_ONLY` | Deterministic native APIs, Accessibility & allowlisted Shizuku only | Never |
| `ORIGINAL_LUIMAS` | Preserved original Luimas system | Never |
| `CHATGPT_BRIDGE` | Always use official ChatGPT Android app | Never |
| `FREEAI_BACKGROUND` | Always use optional FreeAi Termux worker | Never |
| `INTELLIGENT_AUTO` | Deterministic local → healthy FreeAi (non-sensitive only) → ChatGPT Bridge fallback | Bounded fallback only when permitted |

## Safeguards

- **Per-provider circuit breaker**: opens after 3 consecutive failures with a 30 s cooldown before retrying.
- **Privacy-sensitive task guard**: tasks mentioning passwords, OTPs, bank/UPI/payments, card numbers, Aadhaar/passport, API keys, tokens, medical or tax info refuse automatic routing to third-party FreeAi.
- **No action replay on fallback**: provider fallback uses `LoopCheckpoint` history so previously executed device actions are never repeated.
- **Observability snapshot** (`RoutingObservabilitySnapshot`): tracks `selectedProvider`, `selectionReason`, `executionBackend`, `usedAi`, `aiCycles`, `corrections`, `fallbacks`, per-stage timings (`promptInsertMs`, `aiResponseMs`, `appLaunchMs`, `shellExecMs`, `screenCaptureMs`, `verificationMs`, `totalDurationMs`), `finalForeground`, `finalStatus`, and `verificationStage`.
