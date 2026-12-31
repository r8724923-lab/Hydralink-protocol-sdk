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