# Sessions, AI traces and profiles

## Sessions (`/sessions`)

Open **Sessions** in a browser or mobile project. A session connects errors, requests, events and any available replay for one visit. A session without a recording can still have a useful timeline.

- **Browser.** SDK 2.x reports sessions by default and buffers replay and breadcrumbs until an error, trigger or capture requests them. Set `recordAllSessions: true` or use a [Data Collection rule](data-collection.md) to stream whole sessions. With 1.x, only `recordAllSessions: true` creates session records. Otherwise, check the issue for an exception clip.
- **Flutter.** SDK 2.x records the widget tree as a wireframe. On Android, iOS or macOS the `traceway_video` add-on can record MP4 clips when a hardware encoder is available. Set `screenCaptureMode` in the app or `replay.captureMode` in a rule. Each session uses one format.
- **iOS and Android.** SDK 2.x records wireframes of native views and Jetpack Compose screens. The dashboard plays these with rrweb.
- **React Native.** SDK 2.1.0 or later reports sessions from JavaScript and uses the Android and iOS recorders for replay. Expo Go lacks the native module. Use a development build to record replay.

In wireframes, the soft keyboard appears as a neutral box. The app's `replayImages` option limits which images a `replay.images` rule can include. Use a privacy mask to hide sensitive content.

- A crash, an `AppHang`, or an ANR or native crash reported at the next start carries the session it happened in, so it is listed under that session's **Exceptions in this session**.
- The default limits are 15 minutes without activity and 60 minutes in total. The browser SDK can continue a session across page loads in the same tab. If a closing event never arrives, the server can infer the end from the last recorded activity.
- **Browser attributes** include `url`, `path`, `referrer`, `userAgent`, `language`, `platform`, `viewport`, `screen` and `timezone`. The server adds `client.ip`. The app adds its own with `setAttribute` / `setAttributes` (for example `user.id`, the key captures and rules target, and `tenant`).
- **The list**: search a session id, IP or attribute value. Attribute filters use **is** (case sensitive), **is not**, **contains** or **doesn't contain** (case insensitive), and all filters must match. Columns: session, attributes (click one to filter), started, duration, version. Filters are kept in the URL.
- **A session**: started, duration, app version, attributes, the replay player (rrweb for web and for the app wireframes, whose header shows the platform icon and "Wireframe replay"; video for Flutter's screen recording, headed "Flutter Screen Recording") with speed and fullscreen, **Logs** and **Actions** tabs synced to the replay (in Flutter, iOS and Android projects a tap row reads like `Tap MaterialButton#pay “Pay now” on /CheckoutActivity`: the recorded selector, the text or label it shows and the screen; their recording-reason tags write click steps as `tap(…)`), and **Exceptions in this session**, each linking to its issue.
- From an issue, **View full session** opens the session the exception happened in. Distribution widgets can also open **Slow sessions** from retained exemplars. Recording-reason filters find trigger-selected journeys, with historical trigger names/sequences retained after rules change. Captures target a device, user or session and show delivery/application/data status; a saved capture does not prove data arrived.

<!-- cli -->
Replay itself is dashboard only. Read: `traceway sessions list` (MCP `list_sessions`; `--since`, `--search` by session id, client IP or an attribute value such as a user id or email) lists sessions with their start, duration, version, replay and user; `traceway sessions show <id> --started-at <t>` (MCP `get_session`; the start is looked up among the last 30 days when left out) returns the session and its exceptions.
<!-- mcp -->
Replay itself is dashboard only. Read: `traceway sessions list` (`--since`, `--search` by session id, client IP or an attribute value such as a user id or email) lists sessions with their start, duration, version, replay and user; `traceway sessions show <id> --started-at <t>` (the start is looked up among the last 30 days when left out) returns the session and its exceptions.
<!-- end -->

## AI traces (`/ai-traces`)

**AI Traces** is available in backend projects. Traceway counts one call per OpenInference `LLM` span, or per span with `gen_ai.*` attributes and no OpenInference kind. Give each model call its own span. Endpoint and task classification runs first.

Calls show duration and any reported model, provider, operation, finish reason, user ID, token counts, costs, attributes and tool calls. Traceway uses the reported total cost or sums the input and output costs. A zero can mean pricing data is missing. The chat view requires captured prompts and completions.

Choose a page under **AI Traces** in the sidebar.

| Page | What it shows |
|---|---|
| **Traces** | Calls grouped by trace name (the agent or workflow): calls, typical and slow duration, total tokens, total cost, last seen. Sorted by cost. A trace name opens tiles (average, median and P95 duration, total cost, total tokens) and its calls (model, tokens in and out, cost, provider), and each call opens its detail. |
| **Conversations** | Calls grouped into conversations: user, turns, tools, models, tokens, cost, last seen. Conversations above the 95th percentile of cost or turns are highlighted. Filter by flagged only, model or tool, and search conversation ids, users, models, tools and flagged terms. A **Flagged terms** button edits the project's terms in place. A conversation opens a chat timeline with tool calls inline, per-turn cost, and a Raw JSON view. |
| **Users** | Searchable. Per user: conversations, calls, median turns, average cost per conversation, total cost, flagged conversations, last seen |

Set `trace.name` to group calls by feature (the span name is the fallback). Set `user.id` to a stable customer ID for **Users**.

For **Conversations**, Traceway uses the first nonempty value from `gen_ai.conversation.id` on the span, `session.id` on the span, `session.id` on the resource, then the trace ID as a UUID. A single trace can include several model calls. Give each chat a distinct conversation ID shared across its requests. The timeline lists up to 1,000 turns and loads messages for the first 200.

With project write access, use **AI Traces > Conversations > Flagged terms**. Owners and admins can also open **Project Settings > AI**. English is enabled by default. Other packs cover German, Spanish, French, Italian, Portuguese and Serbian. Add up to 200 custom terms, one per line. Matching is case-insensitive and uses word boundaries. Only newly received calls are checked. **AI Flagged Content** can alert on matches.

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
