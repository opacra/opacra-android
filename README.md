# Opacra Wallet for Android

A light wallet for OPCA on Android phones. The wallet keeps its keys on the phone and scans the
chain through a node you choose. It does not mine, send analytics, sync in the background or retry
payments by itself.

- Version 1.0.0, package `org.opacra.wallet`
- Android 9 or newer, 64-bit ARM phones (arm64-v8a)
- Create or restore a wallet (25 recovery words), PIN with optional fingerprint unlock
- Receive with an address, QR code or share sheet; send with a review step before anything is signed
- History, node choice, full rescan, licence pages that work offline

Keep small amounts on the phone and use the desktop wallet as your main wallet.

## Download and verify

Releases are on the [Releases page](../../releases). Each release has:

- `opacra-wallet-<version>-arm64.apk`, the signed app
- `SHA256SUMS-android-v<version>.asc`, the APK hash signed with the Opacra release key
  (fingerprint `D861 7219 6FEC AAB6 84F5  B3FD CB65 D212 D0B1 162B`, the same key as the desktop releases)

```
gpg --verify SHA256SUMS-android-v1.0.0.asc
sha256sum -c SHA256SUMS-android-v1.0.0.asc
```

The app signing certificate, which every future update will also use, has this SHA-256 fingerprint:

```
C1:D5:AF:A5:99:D7:4B:E0:FD:D2:55:18:CC:50:B5:25:67:BC:34:A1:BA:8C:FD:9A:B0:F4:FE:B5:0C:66:EE:12
```

Check it with `apksigner verify --print-certs opacra-wallet-1.0.0-arm64.apk`.

## Build it yourself

The release can be rebuilt from this source. Your build will match the published APK file for
file, apart from the signature. See [BUILDING.md](BUILDING.md).

## Layout

| Folder | Contents |
|---|---|
| `app/` | Android app (Kotlin), Gradle build, bundled licence texts |
| `native/` | JNI bridge between the app and the wallet core |
| `mobile-core/` | Opacra wallet core with the mobile changes (network limits, TLS checks, send checks) |
| `scripts/` | Build scripts, pinned third-party sources, release comparison |
| `tests/` | Native test used by the debug build |

## Licence

BSD 3-Clause for the app, JNI bridge and scripts (see [LICENSE](LICENSE)). The wallet core and the
third-party libraries keep their own licences; all texts are bundled in the app under Settings, Licences.
