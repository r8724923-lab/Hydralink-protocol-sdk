# HydraLink Protocol SDK

Multi-platform SDK sources and wrappers for Android, iOS/macOS, Windows, Flutter,
and React Native.

- **Android:** `sdk/android` (Kotlin library; release artifact:
  `hydralink-sdk-release.aar`)
- **Apple platforms:** `sdk/ios` (also available as a Swift package from the
  repository root; iOS 15+, macOS 12+)
- **Windows:** `sdk/windows-js`
- **Flutter:** `sdk/flutter` (native MethodChannel plugin)
- **React Native:** `sdk/react-native` (typed `NativeModules.HydraLinkModule`
  facade)

Flutter calls `HydraLinkFlutter.init`, `sendProtectedPayload`, and
`checkUrlSafety`. React Native exposes the same operations through
`HydraLinkModule`. Both wrappers require platform credentials at initialization;
payload submission requires a fallback URL for the Android SDK (the iOS SDK
ignores that field).

Publishing the `v4.2.0` GitHub Release builds and attaches the Android AAR,
Windows SDK archive, and signed-free iOS/macOS XCFramework archive.

## Android Agent Release Signing

The Android Agent release workflow requires a persistent signing keystore. Create
it once on a trusted local machine; do not commit the keystore or upload it as a
workflow artifact:

```sh
keytool -genkeypair -v \
  -keystore hydralink-release.jks \
  -alias hydralink \
  -keyalg RSA -keysize 2048 -validity 10000 \
  -dname "CN=HydraLink,O=HydraLink,C=NG"
base64 -w 0 hydralink-release.jks > hydralink-release.jks.base64
```

`keytool` prompts for keystore and key passwords. Save those passwords securely,
then add these repository Actions secrets under **Settings → Secrets and
variables → Actions**:

- `RELEASE_KEYSTORE_BASE64`: the contents of `hydralink-release.jks.base64`
- `RELEASE_KEYSTORE_PASSWORD`: the keystore password
- `RELEASE_KEY_ALIAS`: `hydralink`
- `RELEASE_KEY_PASSWORD`: the key password

Keep the keystore and passwords backed up securely. Every Android Agent release
must use this same keystore to install as an update to earlier releases. The
release workflow fails rather than producing a debug-signed build when signing
secrets are missing.
