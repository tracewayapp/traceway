# Alerts

Open **Alerts** in the project sidebar. Start with **Channels**, then create a rule that uses the channel.

| Page | What it holds |
|---|---|
| **Channels** (`/notifications`) | Where notifications go. Create a channel first, then attach rules to it. |
| **Rules** (`/notifications/rules`) | When to notify. Each rule watches one condition and sends to exactly one channel. A channel can serve many rules. |
| **History** (`/notifications/history`) | Notification outcomes, including failed deliveries |

Rules and channels belong to a project and only see that project's data. Channels have their own On/Off switch, and a rule only runs while its channel is on. Changing them needs write access on the project. Browser and mobile projects offer New Issue, Metric Threshold, Release Regression and the two SLO rule types. See [rum.md](rum.md) for release/device-mix comparisons, effective sample-size gates, delayed client uploads and frontend objectives.

## Channels

| Type | Configuration | What it sends |
|---|---|---|
| **Email** | 1 to 10 recipient addresses | An HTML email per alert |
| **Slack** | Incoming webhook URL, optional channel override and username | An attachment coloured by severity: blue info, orange warning, red critical, green recovery |
| **Webhook** | URL, method (POST or PUT), optional headers, optional HMAC secret | JSON with `subject`, `body`, `severity`, `ruleType`, `ruleName`, `url`, `timestamp`. With a secret, `X-Traceway-Signature: sha256=<hex>` |
| **GitHub** | Fine-grained token with Issues read and write, owner, repo, optional labels | A GitHub issue. These issues can start the Auto-Fix agent in the repository. |
| **Pushover** | User key and app token, optional device, priority (normal, high, or emergency with a retry of 30 s or more, an expiry up to 10800 s and an optional callback URL), sound, HTML formatting, TTL | A push notification with the dashboard link |
| **Telegram** | Bot token and chat id | A message, cut at 4096 characters with the link kept |
| **Escalation policy** | An escalation policy of the same organization | Nothing by itself: it opens an on-call **page** that escalates until someone acknowledges (`on-call.md`) |

SMS is not a channel type. It is a personal on-call contact method.

Every channel has a **Test** button that sends "Traceway Test Notification". On an escalation channel, Test opens a **real page** and notifies whoever is on call. Resolve that page when done. Testing again while it is still open is refused.

Alert subjects look like `[<Project>] New error: TypeError` or `[<Project>] Check "api" is down`. Exception alerts carry the exception id, hash, occurred-at time, app version, server, the endpoint or task, the stack trace, the attributes and a link to `/issues/<hash>`. Those three fields (hash, exception id, occurred at) are what an agent needs to open the occurrence (see the `notifications` knowledge in the read skill).

## Rule settings shared by every type

| Setting | Meaning |
|---|---|
| Name | Up to 200 characters, shown in every notification |
| Channel | Exactly one |
| Cooldown | Minimum time between notifications for the same condition. Default 15 minutes. |
| Severity | **Auto** (derived from how bad the condition is) or a fixed Critical, Warning or Info. Recovery notices are always Info. |
| Enabled | New rules start enabled. A rule runs only while both it and its channel are enabled. |

## Rule types

The numbers in brackets are what the evaluator uses when a setting is missing. The **New Rule** form starts every type at the same values (5%, 5 minutes, 10 requests, 500 ms, `*`), so set each field on purpose.

| Rule | Fires when | Settings | Auto severity |
|---|---|---|---|
| **New Issue** | An exception hash is seen for the first time, or again for the first time after it was archived | Ignore patterns: comma-separated, case-insensitive substrings matched against the error type (the first stack line up to its first `:`). `*` is stripped, not a wildcard. | Critical |
| **Error Regression** | An archived (resolved) issue occurs again | None | Critical |
| **Error Rate** | The 5xx share across all endpoints exceeds a percentage | Threshold 5%, lookback 5 min, min requests 10 | Warning, Critical at 2x |
| **Error Count** | Errors in the window reach a count (captured messages are not counted) | Threshold 100, lookback 60 min | Warning, Critical at 5x |
| **Endpoint Error Rate** | One endpoint's 5xx share exceeds a percentage | A specific endpoint (`*` matches nothing here), threshold 2%, lookback 10 min, min requests 20 | Warning, Critical at 2x |
| **Endpoint P95** / **Endpoint P99** | The percentile exceeds a threshold | Endpoint or `*` for all, threshold 500 ms, lookback 5 min | Warning |
| **Apdex Drop** | Apdex falls below a threshold | Threshold 0.85, lookback 15 min, min requests | Warning, Critical below 0.5 |
| **Throughput Drop** | Requests drop versus the baseline window just before, scaled to the same length. No baseline traffic, no alert. | Drop 50%, lookback 15 min, baseline 60 min | Warning, Critical at 80% or more |
| **Impact Score Critical / High / Medium** | An endpoint newly enters the level (0.75, 0.50, 0.25) over the trailing 24 hours. Fires once on entry, again only after it leaves and comes back. The first run after the rule is created or its condition is edited only records the baseline; a restart keeps it. | Min requests 50 | Critical / Warning / Info |
| **Task Duration** | A task's P95 duration exceeds a threshold | Task or `*`, threshold 30000 ms, lookback 30 min | Warning |
| **Task Failure Rate** | The share of task runs with an exception on their own span exceeds a percentage | Task or `*`, threshold 10%, lookback 60 min, min executions 5 | Warning, Critical at 2x |
| **Metric Threshold** | An aggregated metric violates a comparison. No data in the window, no alert. | Metric, aggregation (avg, max, min, sum, p95, p99, last), operator (gt, gte, lt, lte, eq), value 90, lookback 5 min | Warning, Critical when 20% past the value, recovery Info for a grouped series |
| **Release Regression** | The newest release regresses against the busiest eligible earlier release. With **Compare Within**, each segment alerts separately. | Metric, aggregation (p75), threshold 20%, minimum 100 observations, lookback 180 minutes | Warning, Critical above twice the threshold |
| **No Data** | No telemetry of a kind for N minutes. `any` fires only when all four kinds are silent. | Data type (any, endpoints, exceptions, metrics, tasks), 10 min | Critical |
| **AI Trace Cost** | One AI call costs at least the threshold | Trace name or `*`, $0.50 | Warning, Critical at 3x |
| **AI Conversation Cost** | One conversation's cost over 24 hours reaches the threshold | $5 | Warning, Critical at 3x |
| **AI Flagged Content** | An AI call matches a flagged term. The terms come from the project's AI settings. | Optional term list (empty means any flagged match) | Warning |
| **Monitor Down** | Any monitor in the project goes down, plus a recovery notice when it comes back | None | Critical, recovery Info |
| **SLO Burn Rate** | An SLO spends its error budget faster than the threshold over both the long and the short window, plus a recovery notice once either window calms down. Fires on the transition only. | SLO, long window 60 min, short window 5 min, threshold 14.4x; presets Fast 14.4x 1h/5m, Slow 6x 6h/30m, Long 1x 3d/6h; both windows round up to whole slices of a metric SLO | Warning, Critical at 2x the threshold, recovery Info |
| **SLO Budget Consumed** | An SLO has used at least a share of its window's error budget, plus a recovery notice when the budget recovers. Fires on the transition only. | SLO, consumed 80% | Warning, Critical at 100%, recovery Info |

Metric Threshold supports a `tags` filter and `groupBy` dimensions. Without grouping, aggregation spans the matching series; prefer `max` (or `min` for lower-is-bad metrics) where one bad host could hide in an average.

With **Group By Tags** (`groupBy`), each tag combination has its own cooldown and escalation page.

- Each evaluation can alert on up to 50 series individually. The remaining breaches go into one “N more series” notice.
- When a series recovers, Traceway sends an Info notice or resolves that series' escalation page.
- A silent series stays open for an hour while other series still report, then closes with a “stopped reporting” notice. An incomplete scan, a silent metric or too few observations to evaluate a distribution can leave an alert open.
- The summary clears when a complete scan finds data and all reported series are within the threshold.

Apdex uses fixed bands: satisfied up to 750 ms, tolerating up to 1500 ms, anything slower or a 5xx is frustrated. Apdex = (satisfied + tolerating / 2) / total.

## When rules run

- **On ingest**: New Issue, Error Regression, AI Trace Cost, AI Conversation Cost, AI Flagged Content. These fire within seconds.
- **On state change**: Monitor Down, the moment a probe flips the monitor.
- **Polled**: everything else, every 60 seconds by default (self-hosted: `NOTIFICATION_POLL_SECONDS`).
- **SLO rules** are polled too, but read the SLO's precomputed buckets (refreshed every `SLO_POLL_SECONDS`, 60 by default) instead of raw telemetry, and they are evaluated during their cooldown so a recovery notice is never delayed by it. A recovery notice does not restart the cooldown.

Most polled rules skip evaluation during cooldown. Grouped Metric Threshold rules keep checking other series and recoveries. Release Regression checks every poll and remembers which releases and segments it has already reported.

- **Ingest rules** track the cooldown per issue fingerprint, trace name or conversation. Two different new errors can alert a minute apart.
- **Restarts and replicas.** The main database holds cooldowns across instances. For grouped metrics, a recovered series or one included only in the summary can alert early after a restart or on another instance.

- **Monitor Down** has no cooldown: it alerts once when a monitor goes down and once when it recovers. Each new outage alerts immediately; use the monitor's consecutive-failure threshold to reduce flapping alerts. If one rule's alert cannot be queued, the monitor still changes state and the other rules still alert; that rule's history shows the notification as failed with the reason.
- The cooldown cannot be 0. Empty or 0 becomes 15 minutes.
- **Changing** a rule's type, channel or condition resets its cooldown and its per-item memory, so the new settings apply at once. Renaming it, changing its cooldown or severity, or toggling it does not.

Queued notifications keep the channel settings in effect when the rule fired. Temporary failures get up to four retries after 1, 5, 15 and 60 minutes. Permanent rejections fail immediately.

## Disable versus snooze

- **Disable** turns a rule off until someone turns it back on. The dashboard asks for confirmation.
- **Snooze** mutes a rule for a set time and it comes back on its own. The dashboard offers 30 minutes and 1, 4, 8 or 24 hours. Clearing the snooze turns it back on early.
- A disabled rule is not evaluated. Snooze mutes new notifications, but a Monitor Down rule still resolves its existing on-call page when the monitor recovers. Neither queues new alerts while muted or catches up afterwards.

During a known incident or a deploy, snooze the noisy rule rather than disabling it: a snooze cannot be forgotten in the off position.

The Rules table shows each rule's status as **On**, **Off** or **Snoozed**.

## History

The History page lists every notification with severity, rule, subject (linking to the page it is about), channel, status and time. It has search and a time range. Statuses:

| Status | Meaning |
|---|---|
| Sent | Delivered. On an escalation channel, a page was opened. |
| Failed | The notification could not be queued, retries ran out, or the destination rejected it permanently (for example, HTTP 404 from a webhook). Check the recorded error. |
| Deduped | An escalation alert folded into a page that was already open |

History opens on the last 7 days.

## Reading and changing it from an agent

| Task | CLI | MCP tool |
|---|---|---|
| List rules with enabled and snoozed state | `traceway alerts list` | `list_notification_rules` |
| Turn a rule on or off (write) | `traceway-write alerts enable <id>` / `disable <id>` | `set_notification_rule_enabled` |
| Snooze a rule (write) | `traceway-write alerts snooze <id> --minutes N` (0 clears) | `snooze_notification_rule` |

<!-- cli -->
The write CLI also supports `channels list/create/update/delete/test`, `alerts create/update/delete` and `notification-history list --file query.json`. Create/update take `--file` JSON; `channels validate create --file F` and `alerts validate create --file F` check request envelopes offline. MCP exposes corresponding notification-channel and notification-rule tools. Detailed payloads and examples live in the write skill's `alert-configuration.md` (MCP: `traceway://knowledge/alert-configuration`). Channels hold credentials and webhook URLs: handle configuration as sensitive. Tests send real notifications; an escalation test opens a real page.
<!-- mcp -->
The write server also creates, updates, deletes and tests channels and rules (`create_notification_channel`, `test_notification_channel`, `create_notification_rule` and the rest), with the JSON object as `data`, and reads delivery history with `list_notification_history`. Detailed payloads and examples live in `traceway://knowledge/alert-configuration` on the write server. Channels hold credentials and webhook URLs: handle configuration as sensitive. Tests send real notifications; an escalation test opens a real page.
<!-- end -->

To resolve an alert someone pasted, the read skill's `notifications` section explains how to go from an exception or performance alert to the data behind it.
