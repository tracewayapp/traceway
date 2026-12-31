# Mobile Apps

Use this guide for Step 7 of SKILL.md. Find the installed SDK version in the lockfile or build files. Use the platform SDK and keep an existing integration on its current major version unless the user wants a migration.

## Flutter

- Install with `flutter pub add 'traceway:^2.3.0'`. Start the app with `Traceway.run(token: const String.fromEnvironment('TRACEWAY_TOKEN'), options: TracewayOptions(...), child: MyApp())` and build with `flutter run --dart-define-from-file=.env`.
- Add `Traceway.navigatorObserver` to `MaterialApp(navigatorObservers: …)` or the `observers` in go_router to record screen names.
- Check **Flutter Performance**, sessions and wireframe replay. The SDK captures Dart errors, `print`, `package:logging` and `Traceway.log` lines, request spans and `app.*` metrics. Native crashes need the native Android or iOS SDK in the host app. Video replay requires the separate `traceway_video` add-on.
- For `--obfuscate --split-debug-info` builds, upload the `.symbols` files with `dart run traceway:upload_symbols`.

See [flutter.md](flutter.md) and the [Flutter guide](https://docs.tracewayapp.com/client/flutter).

## Android

- Add `implementation("com.tracewayapp:traceway:2.3.0")` from Maven Central. Enable core library desugaring if `minSdk` is below 26.
- Read the token from `local.properties` into a `buildConfigField`. In `Application.onCreate()` call `Traceway.init(this, TracewayOptions(token = BuildConfig.TRACEWAY_TOKEN, screenCapture = true))`.
- Apply `com.tracewayapp.symbols` version `2.1.0` to upload R8 `mapping.txt` files with the upload token and capture `android.util.Log` and Timber lines. Add `TracewayOkHttpInterceptor` to trace OkHttp requests.
- Check **Mobile Performance**, sessions and wireframe replay for Views and Jetpack Compose. The SDK captures uncaught exceptions, app hangs, `System.out`, `System.err`, `Traceway.log`, screens and taps. On API 30 and later it also reads exit reasons for ANRs and native crashes.

See [android.md](android.md) and the [Android guide](https://docs.tracewayapp.com/client/android).

## iOS

- Add `https://github.com/tracewayapp/traceway-ios.git` with Swift Package Manager, `from: "2.3.0"` (Xcode 26.4 or later). [ios.md](ios.md) covers project generators, `project.pbxproj`, an Objective-C bridge and the OpenTelemetry export path for stacks without a Traceway SDK.
- Read the token from an untracked `Traceway.xcconfig` through an `Info.plist` key. Call `Traceway.initialize(token: …, options: TracewayOptions(screenCapture: true))` as early as possible. In SwiftUI, name screens with `.tracewayScreen("/path")` and controls with `.tracewayIdentifier("pay")`.
- Check **Mobile Performance**, sessions, taps, requests and wireframe replay. The SDK reports app hangs, MetricKit crashes and watchdog terminations. Uncaught `NSException`s and fatal signals upload on the next launch. Logs include `NSLog`, `os_log` and `Logger`. Enable `captureStdout` for `print`.
- Upload each release build's dSYMs with the upload token so crash reports include symbols.

See the [iOS guide](https://docs.tracewayapp.com/client/ios).

## React Native

1. **Install.** Use React Native 0.76 or later. Check `npm view @tracewayapp/react-native dist-tags --json`. For a new app, run `npm install @tracewayapp/react-native` if `latest` matches the stable 2.x version on **Connection**. Otherwise, check `npm view @tracewayapp/react-native@2 version` and install the verified release explicitly, for example `npm install @tracewayapp/react-native@2.3.0`. If you can't verify a compatible release, follow Step 7.
2. **Build.** With Expo, add `"plugins": ["@tracewayapp/react-native"]` to `app.json`. Use a development build (`npx expo run:android`, `npx expo run:ios` or EAS Build). Expo Go cannot load the recorder. Without Expo, run `cd ios && USE_FRAMEWORKS=dynamic pod install` (Xcode 26.4 or later). Add `android { packaging { resources { excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF" } } }` to `android/app/build.gradle`.
3. **Start.** Wrap the root component in `<TracewayProvider token={process.env.EXPO_PUBLIC_TRACEWAY_TOKEN}>` in `App.tsx` or Expo Router's root `_layout.tsx`. Add `baseUrl={process.env.EXPO_PUBLIC_TRACEWAY_URL}` only for self-hosting. Outside React, call `init({ token, baseUrl })`. The 1.x and 2.0 `connectionString` option is deprecated.
4. **Check the token.** Expo inlines literal `process.env.EXPO_PUBLIC_…` references from env files at build time. Restart Metro after changes. In bare React Native, use the app's existing env loader, such as `Config.TRACEWAY_TOKEN` from `react-native-config`. A missing token leaves the SDK off and logs a warning.
5. **Record screen changes.** Call `recordNavigation(path, action, from, route)`. In React Navigation use `NavigationContainer`'s `onReady` and `onStateChange`. In Expo Router use an effect on `usePathname()` in the root layout.
6. **Check replay.** Rebuild the app for native wireframe recording. Use `<TracewayMask>` around sensitive content. A `testID` of `traceway-mask` or `traceway-blank` on a single element does not reliably mask its children. If the app also starts the native SDK, disable its `screenCapture` to avoid running two recorders.
7. **Upload source maps.** For releases, upload the Hermes map (`index.android.bundle.map` or `main.jsbundle.map`) with `traceway-sourcemaps`. Generate an upload token on **Connection** if needed.

Check **React Native Performance** for sessions, users, fatal JavaScript errors and requests. The SDK also records render errors, unhandled rejections, console lines, `XMLHttpRequest`, `fetch` and taps. Native crashes, hangs, app start and frame metrics are outside its coverage. See the [React Native guide](https://docs.tracewayapp.com/client/react-native).

## Testing against a local server

Keep the server's original URL for upload tools running on the host. For the app, check that the device can reach that URL.

- The iOS Simulator can reach the Mac at `localhost`.
- For Android over USB or an emulator, run `adb reverse tcp:8082 tcp:8082` to use `localhost:8082`. An emulator can also reach the host at `10.0.2.2`.
- A phone on Wi-Fi needs the host's LAN address.

For plain HTTP, restrict any exception to debug builds. On Android 9+ allow cleartext to the test host in a debug network security config. On iOS use `NSAppTransportSecurity` › `NSAllowsLocalNetworking` for local networking. HTTPS requires neither change. Tell the user when the app needs a different address from the upload tools.

## Exporting to another OpenTelemetry receiver

On [Flutter](flutter.md), [Android](android.md) and [iOS](ios.md), use `telemetry` to send logs, request spans and metrics to another OTLP/HTTP receiver. Keep the Traceway token if the app still needs Traceway for errors, sessions, replay and Data Collection.

The React Native SDK sends telemetry only to Traceway.
