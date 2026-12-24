# Third-Party Notices & Attributions

This experimental branch (`experiment/chatgpt-android-bridge`) preserves and honors licenses and attribution notices for referenced open-source projects.

## OpenPhoneUse / Luimas

- Upstream base: `joungminsung/OpenPhoneUse` (MIT License — see `LICENSE`).

## Minitap `mobile-use`

- Repository: https://github.com/minitap-ai/mobile-use
- Copyright: Copyright 2025-2026 Minitap, Inc.
- License: Apache License, Version 2.0
- Attribution: Architectural patterns for device controller abstraction, UI hierarchy lookup & verification, bounded retry/recovery, and post-action state validation in `com.phoneuse.bridge` (`ActionVerifier`, `ErrorRecoveryManager`, `BridgeExecutor`) were informed by Minitap, Inc.'s `mobile-use` repository. No Python framework code was bundled into the Android APK.

## Shizuku / Shizuku-API

- Repositories:
  - https://github.com/RikkaApps/Shizuku (Apache License, Version 2.0)
  - https://github.com/RikkaApps/Shizuku-API (MIT License)
- Artifacts used: `dev.rikka.shizuku:api:13.1.5` and `dev.rikka.shizuku:provider:13.1.5`
- Usage: Optional non-root ADB shell IPC backend using the official `UserService` AIDL pattern (`com.phoneuse.bridge.shizuku`).
