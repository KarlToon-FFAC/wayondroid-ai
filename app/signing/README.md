# Wayondroid AI Fixed Test Signing Key

`wayondroid-testkey.jks` is a **public AOSP-style test signing key** committed intentionally for debug / P0 pre-release builds of:
- Host app (`com.hexadecinull.vineos.debug`)
- Guest console app (`ai.agentos.console`)

## Why it is in git
GitHub Actions runners previously generated an ephemeral random `debug.keystore` on every run with `versionCode = 1`, which caused Android to reject in-place upgrades with `INSTALL_FAILED_UPDATE_INCOMPATIBLE`. Sharing a single fixed testkey across local developer builds and CI guarantees seamless in-app upgrades across releases.

- **Keystore**: `app/signing/wayondroid-testkey.jks` (PKCS12)
- **Alias**: `wayondroid-testkey`
- **Password**: `wayondroid-testkey`
- **Certificate SHA-256**: `DE:4E:F3:43:D4:03:9F:B4:03:8D:E1:46:E5:CE:06:63:64:CC:C5:21:54:DE:20:02:63:E8:55:2A:80:FD:4F:A7`

> Do **not** use this testkey for public Play Store / production release builds. Production release builds continue to use local `keystore.properties`.
