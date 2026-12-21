# Experimental DeepSeek Web provider

This branch is a separate experiment, based on the verified local-task-memory
branch (CI #35). No Termux, local listening server, Node.js installation,
or external gateway is needed on Android.

## Testing on Android

1. Install the debug APK from the branch's CI artifacts.
2. In Luimas Settings, open the model provider/account settings and select
   **DeepSeek Web (experimental)**.
3. Enter only your own authorized DeepSeek Web session token and save.
   This is not a standard DeepSeek API key. The token is encrypted by the
   same credential storage as the other model providers.
4. Select `deepseek-chat` and send a simple message.
5. Verify streaming text, multi-turn context, a harmless device tool
   (battery level), and a tool result. Check cancellation and switching
   back to the previous provider.

Normal sign-in (including any CAPTCHA and MFA) is done by the user in their
own browser; the adapter does not implement password login or browser
session extraction. An expired token must be replaced by the user.
Never share tokens in chats, issue reports, screenshots, or source code.
The model runs remotely; prompts and tool results are sent to DeepSeek.
This unofficial experiment depends on the Web service and may stop working
if its endpoints change. Use only where authorized by the service.

## Implementation

- Reuses the Luimas Chat Completions client and tool protocol.
- The provider has its own encrypted credential and chosen model.
- A provider-specific synthetic HTTPS endpoint routes into the APK;
  it is not a real hostname or listening socket.
- A bundled, isolated Android WebView runtime loads the pinned JS adapter,
  with network, file, content access and navigation blocked. Native OkHttp
  handles only allowlisted DeepSeek HTTPS requests, no redirects.
- No imported cookies, account password login or chat deletion functionality.
- The JS package is bundled at build time, with MIT notices included in
  `app/src/main/assets/deepseek-web/`. Upstream: `ds2api@1.0.1` and
  `ts-pattern` (see npm lockfile).

## Development and verification

Run in `tools/deepseek-web`:

```sh
npm ci --ignore-scripts --no-audit --no-fund
npm test
npm run build
```

CI checks that the committed bundle is reproducible, then runs the existing
Android tests, lint and debug APK build. The Termux prototype was tested
with non-streaming/streaming chat and tool calls/results, but the new
Android runtime needs its own device test. No production merge or release
is intended yet.
