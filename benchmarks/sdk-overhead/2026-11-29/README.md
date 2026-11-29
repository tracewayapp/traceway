# SDK overhead and replay field test, 2026-11-29

What the browser, Android, iOS and Flutter SDKs cost a real app, with and without session replay, measured on the
code that shipped after the field-test fixes and the capture rules. These are the numbers behind
[`docs/pages/learn/rum-performance.mdx`](../../../docs/pages/learn/rum-performance.mdx).

## Files

- `results.json` holds everything in one file:
  - `answer`: the short version;
  - `docsTable`: the table on the docs page, per platform;
  - `captureRules`: the limits the mobile SDKs keep to;
  - `perCaptureMainThread`: main-thread time per capture, with how each number was measured;
  - `beforeAndAfter`: 2.1.0 against the shipped code on the same CI machines (Android and iOS);
  - `replayChecks`: the replay checks of one recorded 5-minute journey per platform;
  - `platforms`: the key metrics per scenario and variant;
  - `findings`, `mergedPullRequests` and `open`: what the field test found, what fixed it, and what is still open.
- `summaries/` holds the full per-platform summaries, every metric included, exactly as the benchmark tooling wrote
  them.

## How it was measured

- **The app:** Fieldmart, a small shop app built for each platform, plus a build of it without the SDK.
- **Scenarios:** S1 to S6, from browsing a product grid to a 5-minute shopper's session, plus cold start.
- **Variants:**
  - `off`: the build without the SDK.
  - `off2`: the same build run again, to measure the noise.
  - `core`: the SDK's defaults, without replay.
  - `buffer`: replay kept in memory, uploaded only on an error.
  - `stream-img`: every session streamed with pictures, the heaviest setting.
- **Design:** five blocks per scenario. Within a block every variant runs once, in a seeded order.
- **Statistics:** each SDK variant is compared with `off` from the same block. A cell gives the median of those
  differences and a 95 % bootstrap interval over the blocks.
- **Machines:** GitHub Actions runners:
  - headless Chromium;
  - an Android emulator (API 34);
  - an iPhone 17 Pro Max Simulator;
  - a Linux desktop under Xvfb.

  All are slower than a real phone.

## Reading a cell

Android, the live chart (S3), app CPU time:

```json
{ "scenario": "S3", "metric": "M-CPU-1", "unit": "CPU-seconds",
  "off": { "median": 26.88, "n": 5 },
  "noiseFloor": { "median": 0.09, "ci95": [-0.53, 0.42], "n": 5 },
  "variants": {
    "core":       { "diff": 0.36, "ci95": [-0.59, 0.46], "rel": 0.0134, "n": 5, "verdict": "no measurable change" },
    "stream-img": { "diff": 1.23, "ci95": [1.04, 1.49],  "rel": 0.0458, "n": 5, "verdict": "higher" } } }
```

Here the SDK without replay costs nothing measurable. With every session streamed with pictures it adds 1.23
CPU-seconds over the 90-second scenario, 4.6 % of what the app itself uses.

- `diff`: the median extra cost against the build without the SDK.
- `rel`: the same cost as a fraction of that build's own cost.
- `verdict`: "no measurable change" when the interval includes zero or the change stays inside the noise floor
  (`off2` minus `off`).
