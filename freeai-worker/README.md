# Luimas FreeAi Worker Bundle

Non-destructive Termux bundle derived from the user's actual `FreeAi-source.tar.gz` (`yiaho-cli.js`, `models.json`, `package.json`, `package-lock.json`).

- `original/` — verbatim unmodified uploaded source files (minus trailing `.txt` upload suffix).
- `lib/yiaho-core.js` — shared reusable Puppeteer browser logic (race-free observer, strict MWAI endpoint filtering, streaming stall guard, HTTP 429 bounded backoff, origin validation, PID lockfile, structured errors).
- `yiaho-cli.js` — preserved interactive CLI (`*switch`, `*models`, `*url`, `*refresh`, `exit`) using your original `chrome-profile/`.
- `freeai-worker.js` — authenticated loopback-only (`127.0.0.1:17841`) HTTP worker using an isolated `chrome-profile-worker/`.
- `install-termux.sh` — non-destructive installer preserving `~/yiaho-cli/`.
- `test/worker.test.js` — mocked Node.js unit test suite (`npm test` / `node --test`).

Run tests locally (no Chromium required):
```bash
node --test test/worker.test.js
```

See [`../docs/FREEAI_SETUP.md`](../docs/FREEAI_SETUP.md) for phone setup and privacy disclosures.
