# Remote SDK config (Data Collection)

Remote SDK config decides, per group of clients (browsers or app installs), what the SDK sends right away, what it keeps on the device in case it is needed, and what it drops, without shipping a new build.

- **Supported clients** include browsers (React, Vue.js, Svelte, jQuery), Flutter, iOS and Android running the 2.x SDKs. React Native requires `@tracewayapp/react-native` 2.1.0 or later.
- **Where**: **Data Collection** in the sidebar (`/data-collection`), shown for browser, Flutter, iOS, Android and React Native projects. It lists the **Rules** in order (enable switch, move up and down, edit, delete) with **Preview** and **New Rule**, and below them the **Captures** with their status, refreshed every 15 seconds, and **New Capture**.
- **The rule editor** (**New Rule**, or the pencil on a row; a saved rule opens on its summary) walks through four steps, each one click away at its top:
  1. **What to record**: **Every session, in full** (every error, log line, request, navigation, click or tap and the whole replay sent as they happen: what `recordAllSessions: true` does in the app), **Errors with context** (the SDK defaults written into the rule), **Errors only** (no breadcrumbs, no replay), **Signal by signal** (each signal and **Replay** set to **Unchanged**, **Off**, **Kept** = `buffer` or **Sent** = `stream`, with **Set every signal to**) or **No change** (a rule that only adds triggers or other settings). **More settings** holds **Replay images**, **Replay type** (Flutter), **Sessions**, **Performance metrics**, **All collection** (the kill switch), **Healthy session sample (%)** with **Use 1% baseline**, and **Sessions that record metrics (%)**.
  2. **When to upload**: the built-in error clip as the box **An error happens** (clearing it writes `{"id":"default-exception","enabled":false}`), **Add a moment** (ready-made triggers such as 3 failed requests within a minute, and **A log line appears**, the log-line capture builder), and the **Recording triggers** builder. With every signal and replay on **Sent** the step is marked not needed and skipped.
  3. **Who**: **Every device**, or **Only some devices** with conditions (**Match by** App version, User, Environment, Operating system or any attribute) and **Only … % of the matching devices**.
  4. **Review**: the name (filled in from the choices when empty), the **Enabled** switch, one summary line per step with **Edit**, and **Edit as JSON** for fields the steps cannot set.

  To record every session of every device: **New Rule** › **Every session, in full** › **Next** › **Next** › **New Rule**. A rule row names its preset (**every session in full**, **errors with context**, **errors only**) or lists the signals it sets as sent, kept or off.
- **When changes take effect.** SDKs fetch the rules over OpAMP at startup and on the next poll. The default interval is five minutes (`OPAMP_POLL_INTERVAL_SECONDS` for self-hosted servers), or 60 seconds during a capture. Browsers check when a tab becomes visible after the interval. Android and iOS also poll on return to the foreground. Flutter does so if a poll is due. These native and Flutter SDKs schedule a poll about two seconds after `setAttribute` or a new session. In the browser, call `refreshConfig()` to request a poll.

## Modes and defaults

Every signal is in one mode: **stream** (sent within about a second), **buffer** (kept on the device, sent only when a trigger flushes it or a capture starts) or **off** (dropped, though triggers still see it).

| Signal | Covers | Default |
|---|---|---|
| `errors`, `messages` | Exceptions, `captureMessage` | stream |
| `network` | `fetch` and XHR, as CLIENT spans | buffer |
| `console`, `navigation`, `userActions`, `custom` | Console and `log()` lines (info and above), route changes, clicks, `track()` and `recordAction()` | buffer |
| `webVitals` | Detailed LCP, INP, CLS events | buffer |
| `resourceTiming` | Page and asset load timings | off |
| `longTasks` | Main-thread blocks of 50 ms or more (`browser.long_task`, Chromium only) | off |
| `routeTiming` | How long single-page-app route changes take to render (`browser.route_timing`) | off |
| replay | rrweb session replay | buffer |

### Mobile signals

Apps use `errors`, `messages`, `console`, `network`, `navigation`, `userActions`, `custom` and replay. The editor hides browser-only signals. Use the same rule format across platforms.

- **Flutter** reports Dart errors. For native crashes, instrument the Android or iOS host. Console data includes `print` and `debugPrint` at info, plus `package:logging` and `Traceway.log` at their original levels. Network spans cover `dart:io` HTTP requests. Use `Traceway.track` and `Traceway.recordAction` for custom events.
- **Android** reports uncaught exceptions and `AppHang` issues. On Android 11 or later, it can also report `ApplicationNotResponding` and `NativeCrash` from earlier runs. `System.out` maps to info and `System.err` to error. `Traceway.log` keeps its level. The Gradle plugin’s `logcat` rewrite adds `android.util.Log` and Timber. Use `TracewayOkHttpInterceptor` for OkHttp or `startRequest` and `endRequest` for manual spans.
- **iOS** reports crashes, uncaught `NSException`s, `AppHang`, `Traceway.captureException` and MetricKit’s `NativeCrash` and `WatchdogTermination`. `Traceway.captureMessage` sends messages. Console data includes `Traceway.log` and, on iOS 15 and later, `NSLog`, `os_log` and `Logger`. Set `captureStdout: true` for `print`. URLSession instrumentation records client spans.
- **React Native** reports JavaScript errors, messages, console lines and network activity. Native Android and iOS code records taps and wireframes. A native crash needs separate instrumentation.

On Flutter, Android and iOS, `telemetry` can send ordinary logs, spans and metrics to another OpenTelemetry provider. With a project token, exceptions, messages, session and control records, OpAMP and replay stay with Traceway. Standalone apps without a token don’t poll for rules.

### Replay settings

- Android, iOS and React Native use wireframes. Android reads views and Jetpack Compose semantics. iOS reads the view hierarchy. SwiftUI text can appear as bars when assistive technology is off. `replay.maskAllInputs` defaults to true. Password and secure fields stay masked.
- Flutter uses the widget tree or MP4 video. **Replay type** (`replay.captureMode`) overrides `screenCaptureMode` with `video` or `wireframe`. Video requires `traceway_video` on Android, iOS or macOS. Other SDKs ignore this setting.
- **Replay images** (`replay.images`) applies to browser recordings and mobile wireframes. The stricter of the rule and the app’s `replayImages` option wins. Masked images and Jetpack Compose images use placeholders.

| Policy | Browser | Mobile wireframe |
|---|---|---|
| `off` | Placeholders | Placeholders |
| `wifi` (default) | Keep URLs on any network | Copy images on unmetered connections. Otherwise use placeholders. Flutter can keep network image URLs. |
| `always` | Copy readable images and keep URLs for others | Copy on any network |

Copies use the displayed size, up to 384 px for JPEG (quality 0.45) or 192 px for transparent PNG. Limits include 48 KiB per image, 128 retained images per recorder, 128 KiB per clip or segment and 4 MiB per session. Mobile recorders count a distinct image at a given size once toward the session limit. Check `traceway.replay.images` and `traceway.replay.image_bytes` on session events.

### Performance metrics and sessions

The SDK aggregates performance metrics on the device independently of event and replay settings. For broad coverage, keep `metrics.enabled: true` and `metrics.sampleRate: 1`. The app can disable metrics with `captureMetrics: false`. `metrics.flushSeconds` defaults to 300 and accepts 30 to 3,600. Browser metrics also flush on page hide and session end.

Check the default dashboard for the project, **Web Performance**, **Flutter Performance**, **Mobile Performance** (Android and iOS) or **React Native Performance**. An empty chart may indicate missing data. Early browser `2.0.0-beta.N` versions derive metrics only from uploaded performance events. See [rum.md](rum.md) for available metrics, dimensions, sampling, releases and SLOs.

Session start and end events are sent unless `sessions.enabled` is false. The built-in `default-exception` trigger uploads up to 10 minutes of buffered breadcrumbs and a 30-second replay clip on each exception (5-second cooldown, at most 20 per session). `recordAllSessions: true` in `init()` streams breadcrumbs and replay instead of buffering them.

## How a client's settings are decided

1. **SDK defaults**, as above.
2. **Rules**: every enabled rule whose conditions match the client adds the fields it sets, in list order, and a later rule wins. A rule holds only what it changes. Conditions test what the browser reports (`service.version`, `deployment.environment.name`, `browser.name`, `browser.version`, `os.name`, `user.id`, `session.id`, `service.instance.id`, anything the app sets with `setAttribute`), all must hold, and an optional rollout keeps the rule to a sticky percentage of clients. A rule's settings can also carry triggers and the kill switch (`enabled: false`, which turns everything off for the matching clients).
3. **App and plan limits.** Remote rules respect `capture*`, `replayImages` and `sessions`. For replay, check `sessionRecording` in the browser or React Native and `screenCapture` in Flutter, Android or iOS. Flutter, Android and iOS defaulted `screenCapture` to `false` through 2.1.0. Rules cannot enable replay when the app or the organization's plan has disabled it.
4. **Timed overrides**: a trigger's `stream` action, and captures, which also bring back signals a rule switched off.

**Triggers** run on the device: one to five steps matched in order (event name, signal, severity, log body with `contains`, `icontains`, `starts_with` or `glob`, span status and duration, any attribute), optionally a count within a sliding window, then actions: `flush` (upload the last N seconds, optionally with a replay clip), `stream`, `startReplay`, `emit` (a marker event) or `capture`. There is no regular expression operator on purpose.

### Recording trigger steps

The rule editor's **Recording triggers** builder writes steps that name a user journey: `{"match":{"event":{"type":"click","value":"#pay"}}}`, with `type` one of `click`, `hover`, `navigation` or `log` and an optional `withinSeconds` after the previous step. The same step means different things on the two platforms, because a Flutter app has no DOM and no URL.

| Step | Browser | Flutter (the builder says **Tap** and **Widget selector**) |
|---|---|---|
| `click` | The clicked element or an ancestor matches the CSS selector | The widget under the finger or a widget above it matches the selector |
| `hover` | A pointer enters a matching element, never touch | A mouse pointer enters a matching widget, desktop only |
| `navigation` | The pathname of the page's URL; `/users/{id}` matches one segment | The path of the route arrived at: its name, else `/` and the page widget's type (`/CheckoutPage`), else `/` and the route's type |
| `log` | A console line, an OpenTelemetry log record or `captureMessage`, with a level | A `print` / `debugPrint` line, a `package:logging` record, a `Traceway.log` line or `captureMessage`; the builder offers no level for Flutter projects, so the step matches any level |

In a Flutter project the selector syntax reads widgets: `ElevatedButton` is the widget type, `#pay` is `Key('pay')` or `Semantics(identifier: 'pay')`, `.button` is a `Semantics` role, and the only attributes are `[key=...]`, `[identifier=...]`, `[id=...]` (the string key, else the semantics identifier), `[label=...]` (semantics label or tooltip), `[text=...]` (the text shown) and `[type=...]`. There are no element ids, classes or `data-*` attributes. Keys and semantics identifiers are the stable names; text changes with the wording and the language, and type names are minified in `--obfuscate` builds.

Copy a tap selector from the session’s **Actions** list, for example `ElevatedButton#pay` or `ElevatedButton[text="Print Log Lines"]`. The `browser.user_action.click` record stores it in `browser.css_selector`. Navigation rows show the paths reported through `Traceway.navigatorObserver` or `Traceway.recordNavigation(path)`.

A push or a replace arrives at the new route and a pop arrives at the route it returns to, so a step for `/` also matches coming back to the home screen. Full rules: https://docs.tracewayapp.com/client/flutter#recording-triggers

**Android and iOS.** Use **Tap** and **View selector**. A tap can match the view under the finger or any ancestor. In **Actions**, copy the selector from a recorded tap (`browser.user_action.click`, attribute `browser.css_selector`).

| Selector | Android | iOS |
|---|---|---|
| Type | `MaterialButton` or a superclass such as `Button`. Compose uses a role or kind such as `Checkbox` or `TextField`. | UIKit class such as `UIButton`, case-insensitive, without module or generic arguments |
| `#pay` | `android:id="@+id/pay"` or `Modifier.testTag("pay")` | `accessibilityIdentifier = "pay"` or SwiftUI `.tracewayIdentifier("pay")` |
| `.button` | Role from the view or Compose semantics | Role from accessibility traits or the view class |
| `[key=...]` | `android:tag` | View `tag` |
| `[label=...]` | Content description or tooltip | `accessibilityLabel` |
| `[text=...]` | Displayed text, excluding typed input | Label or button title, excluding typed input |

Both also accept `[identifier=...]` and `[type=...]`.

- **Android.** Hover requires a mouse. For minified builds prefer IDs, test tags, roles or labels, as R8 can rename classes. Match the top activity or fragment (`/CheckoutActivity`, `/CartFragment`) or the path passed to `Traceway.recordNavigation`. See https://docs.tracewayapp.com/client/android#recording-triggers
- **iOS.** Hover is unavailable. UIKit reports paths such as `/CheckoutViewController`. For SwiftUI, use `.tracewayScreen("/checkout")` for navigation and give controls a `.tracewayIdentifier` to distinguish them from the hosting view. You can also report navigation manually with `Traceway.recordNavigation`. See https://docs.tracewayapp.com/client/ios#recording-triggers
- **React Native.** A click step matches the recorded selector, its suffix or one of its parts. Use `testID` for a stable name. Copy a selector from each platform and use separate `os.name` conditions if they differ. Use `recordNavigation` for screen changes. Hover doesn’t match. See https://docs.tracewayapp.com/client/react-native#recording-triggers

### Captures and preview

Start a capture with **New Capture**, **Capture this device** on a session, or the capture options on an issue event. Target a device (`service.instance.id`), user (`user.id`), session or attribute value. Matching clients upload recent buffered data (ten minutes by default) and stream for one minute to 24 hours within the app and plan limits. Up to 20 dashboard captures can be active per project. A trigger’s `capture` action starts a capture on the device.

A capture’s status reflects progress by at least one matching client. It can move from **Waiting for client** through **Delivered · awaiting acknowledgement**, **Applied · awaiting data** and **Collecting**. Final states are **Expired · no data received**, **Completed** and **Cancelled**.

**Preview** shows the document a client with given attributes (and optionally an instance id, which decides rollout buckets) receives from the saved rules and active captures, with plan limits applied. It does not know the app's `init()` options or whether a browser has polled, so it is not proof of what a live browser runs.

## Seeing it work

The SDK reports what it did as log records of the browser or mobile project that always stream unless the kill switch is on: `traceway.config.applied` (with the config hash), `traceway.trigger.fired` and `traceway.capture.started`. Breadcrumbs that were sent are stored once, as log records and spans tagged with `session.id`. The session page reads them for the whole session, and an issue's event card reads the 10 minutes before the exception. A session's overview shows the SDK that recorded it in its **SDK** row (`JavaScript 2.2.0`, `Flutter 2.1.0`, `iOS 2.1.0`, `Android 2.1.0` or `React Native 2.2.0`, or `… v1 · legacy ingestion` for a 1.x client), which tells a 2.x client from a 1.x one.

## Reading and changing it from an agent

| Task | CLI | MCP tool |
|---|---|---|
| List the rules in order, with `updatedAt` | `traceway opamp rules list` | `list_sdk_config_rules` |
| Preview what a client gets | `traceway opamp preview --file client.json` with `{"attributes":{...},"instanceUid":"..."}` | `preview_sdk_config` |
| Create a rule (write) | `traceway-write opamp rules create --file rule.json` | `create_sdk_config_rule` |
| Replace a rule (write) | `traceway-write opamp rules update <id> --file rule.json --expected-updated-at <updatedAt>` | `update_sdk_config_rule` |
| Reorder or delete rules (write) | `traceway-write opamp rules reorder <id>...` / `delete <id>` | `reorder_sdk_config_rules` / `delete_sdk_config_rule` |

Rule writes follow the three opt-in levels in `organization.md`, and the `traceway-write` skill has the playbook. A rule can stream breadcrumbs for every visitor, turn on full-session replay or set `replay.maskAllInputs: false`, so say what a change collects before saving it. Captures are dashboard only, for reading and starting alike.
