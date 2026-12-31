# Sessions, AI traces and profiles

## Sessions (`/sessions`)

Only in the sidebar of browser, Flutter, iOS, Android and React Native projects (backend projects have none). A session represents one visit; it can exist without a replay recording. Available breadcrumbs, requests, errors and replay explain individual experiences, while RUM metrics describe the population (see [rum.md](rum.md)).

- With the 1.x browser SDK, sessions are recorded only when `recordAllSessions: true` is set. Without it, only a short clip from just before each exception is kept, shown on the issue page. The 2.x SDK reports every session unless `sessions: false` is set, but keeps its replay and breadcrumbs on the device by default and uploads them around errors and captures, or for the whole session with `recordAllSessions: true` or a remote SDK config rule (`data-collection.md`).
- The Flutter SDK 2.x reports sessions the same way (`sessions: false` drops only the session records), with breadcrumbs buffered until an error, a trigger or a capture, and replay as a wireframe of the widget tree on every platform, or as an MP4 video on Android, iOS and macOS when the app adds the `traceway_video` package (`screenCaptureMode`, or `replay.captureMode` in a rule; one session is all one or the other): a clip before each exception, or consecutive segments while a capture or rule streams replay. Video is Flutter only.
- The iOS and Android SDKs 2.x report sessions the same way; their replay is always a wireframe of the view hierarchy (iOS) or of the views and Jetpack Compose screens (Android), recorded as rrweb and played by the same player as a browser session. The React Native SDK (2.1.0 or later) reports sessions from JavaScript and records replay with those same two native recorders, so a React Native session's replay is the wireframe of the native views the app renders to; without its native module (Expo Go) a session has no replay. In every app wireframe (Flutter too) pictures appear only when `replay.images` and the app's `replayImages` allow them, masked content is blurred or blanked, and the soft keyboard is a neutral "Keyboard" box whose keys are never recorded.
- A crash, an `AppHang`, or an ANR or native crash reported at the next start carries the session it happened in, so it is listed under that session's **Exceptions in this session**.
- A session ends after 15 minutes of inactivity, at 60 minutes in total, or when the page unloads. The server does not rely on the closing message arriving: it ends the session at the last activity it saw.
- **Attributes**: the SDK stamps `url`, `path`, `referrer`, `userAgent`, `language`, `platform`, `viewport`, `screen` and `timezone`. The server adds `client.ip`. The app adds its own with `setAttribute` / `setAttributes` (for example `user.id`, the key captures and rules target, and `tenant`).
- **The list**: search a session id, IP or attribute value. Attribute filters use **is** (case sensitive), **is not**, **contains** or **doesn't contain** (case insensitive), and all filters must match. Columns: session, attributes (click one to filter), started, duration, version. Filters are kept in the URL.
- **A session**: started, duration, app version, attributes, the replay player (rrweb for web and for the app wireframes, whose header shows the platform icon and "Wireframe replay"; video for Flutter's screen recording, headed "Flutter Screen Recording") with speed and fullscreen, **Logs** and **Actions** tabs synced to the replay (in Flutter, iOS and Android projects a tap row reads like `Tap MaterialButton#pay “Pay now” on /CheckoutActivity`: the recorded selector, the text or label it shows and the screen; their recording-reason tags write click steps as `tap(…)`), and **Exceptions in this session**, each linking to its issue.
- From an issue, **View full session** opens the session the exception happened in. Distribution widgets can also open **Slow sessions** from retained exemplars. Recording-reason filters find trigger-selected journeys, with historical trigger names/sequences retained after rules change. Captures target a device, user or session and show delivery/application/data status; a saved capture does not prove data arrived.

<!-- cli -->
Replay itself is dashboard only. Read: `traceway sessions list` (MCP `list_sessions`; `--since`, `--search` by session id, client IP or an attribute value such as a user id or email) lists sessions with their start, duration, version, replay and user; `traceway sessions show <id> --started-at <t>` (MCP `get_session`; the start is looked up among the last 30 days when left out) returns the session and its exceptions.
<!-- mcp -->
Replay itself is dashboard only. Read: `traceway sessions list` (`--since`, `--search` by session id, client IP or an attribute value such as a user id or email) lists sessions with their start, duration, version, replay and user; `traceway sessions show <id> --started-at <t>` (the start is looked up among the last 30 days when left out) returns the session and its exceptions.
<!-- end -->

## AI traces (`/ai-traces`)

Hidden for browser and mobile projects. One record per LLM call, from an OpenInference span of kind `LLM` or an OpenTelemetry span with `gen_ai.*` attributes and no OpenInference kind, whether it is a root span or a child of a request or job (a span that is already an endpoint or task stays one, so model calls belong on their own child spans).

Each call records: model, provider, duration, input, output, cached, reasoning and total tokens, input, output and total cost, finish reason, operation, user id, tool calls, server, version, attributes, its spans and the full conversation (prompt and completion, rendered as a chat).

Three pages, under **AI Traces** in the sidebar:

| Page | What it shows |
|---|---|
| **Traces** | Calls grouped by trace name (the agent or workflow): calls, typical and slow duration, total tokens, total cost, last seen. Sorted by cost. A trace name opens tiles (average, median and P95 duration, total cost, total tokens) and its calls (model, tokens in and out, cost, provider), and each call opens its detail. |
| **Conversations** | Calls grouped into conversations: user, turns, tools, models, tokens, cost, last seen. Conversations above the 95th percentile of cost or turns are highlighted. Filter by flagged only, model or tool, and search conversation ids, users, models, tools and flagged terms. A **Flagged terms** button edits the project's terms in place. A conversation opens a chat timeline with tool calls inline, per-turn cost, and a Raw JSON view. |
| **Users** | Searchable. Per user: conversations, calls, median turns, average cost per conversation, total cost, flagged conversations, last seen |

A call's conversation id is `gen_ai.conversation.id`, else `session.id`, else the trace id, so one agent run inside a request still groups its calls.

**Flagged content**: at ingest, prompts and completions are matched (whole word, case insensitive) against the language packs and custom terms chosen in the project settings **AI** tab. Packs: English (default), German, Spanish, French, Italian, Portuguese, Serbian. Custom terms: up to 200, one per line. Changes apply to calls ingested afterwards. Flagged calls carry the matched terms, and the **AI Flagged Content** alert rule can notify on them.

Cost alerts: **AI Trace Cost** for one expensive call, **AI Conversation Cost** for a conversation that gets expensive over 24 hours (`alerts.md`).

<!-- cli -->
Read: `traceway ai-traces show <id> --recorded-at <t>`, MCP `get_ai_trace` (one call with its conversation). Lists, conversations and users are dashboard only.
<!-- mcp -->
Read: `traceway ai-traces show <id> --recorded-at <t>` (one call with its conversation). Lists, conversations and users are dashboard only.
<!-- end -->

## Profiles (`/profiles`)

Hidden for browser and mobile projects. Continuous profiles per service. Use them after a waterfall says the time is in the application's own code and the question is which function.

- **The list**: service, profile type, profiles, samples, total, trend, last seen.
- **A service**: profile types CPU, In-Use, Alloc, In-Use Obj, Alloc Obj, Goroutines, Mutex, Block, Wall and Lock (depending on the language). Filter by labels, group by app version or server, and show CPU as cores or per second.
- A trend chart (drag to pick a range), a **flame graph** with search and a collapse-recursion option, a function detail (sandwich) view, and **top functions** with flat and cumulative time.
- **Compare** against a baseline version or server, as a differential flame graph (hotter or cooler) or side by side. This is how to see what a release made slower.
- **Download .pprof** for local tools.

<!-- cli -->
Profiles are dashboard only. There is no CLI or MCP tool.
<!-- mcp -->
Profiles are dashboard only. There is no tool for them.
<!-- end -->
