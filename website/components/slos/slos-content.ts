import type { FaqEntry } from "@/components/faq-structured-data";

// The words of /product/slos, in page order. Every heading is one sentence split once: `grey` is the
// start of the sentence and `ink` the payoff that renders inside <em>.

export type Split = { grey: string; ink: string };

export type SlosSection = {
  id: string;
  title: Split;
  description: string;
  bullets: string[];
  cta?: { label: string; href: string };
  note?: string;
};

export const SLOS_DOCS = "https://docs.tracewayapp.com/learn/slos";

export const SLOS_META = {
  title: "SLOs · Traceway",
  description:
    "Service level objectives over the telemetry you already send: endpoint availability and latency, any span filter, task success, monitor uptime, a metric held under a limit, or crash-free sessions of web and mobile apps. Each one gets a rolling window, an error budget, burn rates and multi-window burn-rate alerts that recover on their own.",
};

export const SLOS_HERO = {
  title: {
    grey: "Put an error budget on every request, job and session",
    ink: "you already send us.",
  } satisfies Split,
  sub: "Decide what counts as a good request, span, task run, monitor probe, page experience or session and what share has to be good, and Traceway measures it against that target over a rolling window of 7, 30 or 90 days. You see the error budget the target leaves and how fast you are burning it, computed from the spans, probes, metrics and sessions Traceway already stores, so there is nothing new to instrument.",
  primary: { label: "Get Started", href: SLOS_DOCS },
  secondary: { label: "Try Traceway Cloud", href: "https://cloud.tracewayapp.com/register" },
  replaces: "Replaces Nobl9",
};

export const SLOS_SECTIONS = {
  frontend: {
    id: "frontend",
    title: { grey: "Hold every frontend release to a speed target", ink: "and see which one got slower." },
    description:
      "Decide what a good interaction is, for example a click the page answers within 200 ms, and what share of interactions has to meet it. Every measured interaction counts toward the objective. Split the objective by release, and a slow release shows up on its own while the overall number still looks fine. A page nobody clicked on reports no INP value, so it never counts as a fast interaction.",
    bullets: [
      "Page loads, clicks, routes and app starts",
      "A separate objective per release, device or country",
      "Burn-rate alerts that wait out one bad minute",
    ],
    cta: { label: "Explore Real User Monitoring", href: "/product/rum" },
    note: "The Shoply Storefront in this screenshot is a demo project of ours.",
  },
  indicators: {
    id: "indicators",
    title: { grey: "Any endpoint, span, task, monitor, metric or session", ink: "can carry an SLO." },
    description:
      "Pick what a good event is and Traceway counts it. An endpoint request is good when it answers below 500 or within a latency threshold. A task run is good when no exception or captured message landed on its span. A monitor probe is good when it came back up, and missed probes do not count. A point metric is cut into slices of 1, 5, 15 or 60 minutes, and each slice is good when its average, minimum, maximum, sum or last value stays on the right side of a limit. A distribution metric can count every observed experience against a threshold instead. Slices without data can count as bad, so a heartbeat that stops sending burns the budget.",
    bullets: [
      "Availability or latency for endpoints and spans",
      "Task success read from each run's span",
      "Monitor uptime straight from the probe results",
      "Metric slices held over or under a limit",
      "Crash-free sessions for web and mobile apps",
    ],
  },
  sessions: {
    id: "sessions",
    title: { grey: "Give every web and mobile release", ink: "its own crash-free sessions budget." },
    description:
      "Browser and mobile projects get the objective app teams live by: the share of sessions that ended without an exception. Create one per app version and every release spends its own budget, so you can point at the release that crashes more than the last one. The 2.x SDKs for the browser, Flutter, Android and iOS, and the React Native SDK from 2.1, report every session unless you switch sessions off. The legacy 1.x browser SDK reports them only with always-on session recording, while in 2.x session reporting no longer depends on replay.",
    bullets: [
      "All versions, or one app version per objective",
      "Captured messages count only if you say so",
      "Web, Flutter, Android, iOS and React Native apps",
      "Burn-rate and budget alerts like every other objective",
    ],
  },
  spans: {
    id: "spans",
    title: { grey: "Filter spans the way the span explorer does", ink: "and give any operation its own target." },
    description:
      "An endpoint SLO covers your HTTP routes, and a span SLO covers any other operation your services trace. It takes the same filters as the span explorer: service, name, kind and exact attribute values. A queue consumer, an outbound call to a payment provider or a GraphQL resolver gets its own objective as long as its spans carry an attribute that identifies it. Preview last 24h runs the indicator against the last day before you save, so you see the share of good events and the counts behind it before you settle on a target.",
    bullets: [
      "Service, name, kind and up to ten attributes",
      "Good on status or on a latency threshold",
      "Preview the last 24 hours before saving",
      "Any OpenTelemetry span, entry point or nested",
    ],
  },
  budget: {
    id: "budget",
    title: { grey: "Stop arguing about", ink: "whether 99.5% is bad" },
    description:
      "With a 99.9% target over 30 days and a million requests, a thousand may fail. The detail page shows the current SLI against the target, how much of that budget is left, and the burn rate over the last hour and the last six hours. At 1x the budget runs out exactly at the end of the window, and at 14.4x a 30-day budget is gone in about two days. The charts plot the SLI against the target line and the cumulative share of the budget the range has used. One click opens the endpoint, task, monitor or sessions page behind the number, or the failing spans in the explorer.",
    bullets: [
      "SLI and budget charts with target lines",
      "Burn rates over 1h and 6h, color coded",
      "One click to the events behind it",
      "Rolling 7, 30 or 90 day windows",
      "Change the window and keep the history",
    ],
  },
  alerts: {
    id: "alerts",
    title: { grey: "Page the on-call engineer for a fast burn", ink: "and post a slow one to chat." },
    description:
      "Two alert rules read the SLO. Burn Rate fires when the budget burns faster than a threshold over both a long and a short window: the long window keeps a one-minute blip from paging anyone, and the short window keeps a burn that already ended from paging. Budget Consumed fires once a set share of the window's budget is gone. Both fire once on the transition, keep their state across restarts and send a recovery notice when the condition clears. On an escalation channel the recovery resolves the on-call page by itself.",
    bullets: [
      "Google SRE workbook presets: Fast, Slow, Long",
      "One alert per burn until it clears",
      "Recovery notices that resolve on-call pages",
      "Each poll reads precomputed buckets",
    ],
  },
  buckets: {
    id: "buckets",
    title: { grey: "A 90-day SLO costs about as much as a 7-day one", ink: "on ClickHouse, SQLite and DuckDB alike." },
    description:
      "A background worker folds the raw rows into good and total buckets, one per minute or per metric slice. It refreshes the recent buckets as late data arrives, and backfills the whole window in chunks after you create or change an objective. The SLI, the budget, the burn rates and the alert rules are all sums over those buckets. That keeps a 90-day objective cheap on an embedded SQLite or DuckDB instance, and the history survives the pruning of the raw telemetry behind it.",
    bullets: [
      "Per-minute buckets on ClickHouse, SQLite and DuckDB",
      "Late data recounted for the last 75 minutes",
      "Longer windows for sessions and tasks",
      "History kept 120 days, whatever the retention",
      "Breached SLOs show when the budget ran out",
    ],
  },
} satisfies Record<string, SlosSection>;

export const SLOS_CALL = {
  title: "Set up your first SLO with us.",
  description:
    "Bring the service you worry about most to a 30-minute call and leave with its objective and burn-rate alert in place.",
  docsHref: SLOS_DOCS,
};

export const SLOS_FAQ_TITLE = "Questions about SLOs";

/** Plain strings only: the same items feed the FAQ list and its FAQPage structured data. */
export const SLOS_FAQ: FaqEntry[] = [
  {
    q: "How is an SLO different from an alert rule?",
    a: "A threshold rule looks at the last few minutes and fires when a number crosses a line. An SLO holds a share of good events to a target over weeks, keeps the history and turns the gap into an error budget. The burn-rate rules then alert on how fast that budget is going, which tells a sustained degradation from a short spike, and the slower presets catch a leak too small to trip a threshold rule.",
  },
  {
    q: "What is an error budget?",
    a: "It is the share of events your target allows to be bad. With a 99.9% target and 1,000,000 requests in the window, 1,000 may fail: 500 failures leave half the budget, and 1,200 put it at minus 20% and the SLO in breach. Every SLO in Traceway shows the budget it has left and charts how much of it a time range used.",
  },
  {
    q: "What is a burn rate?",
    a: "It is the observed bad rate divided by the rate the target allows. At a burn rate of 1 the error budget runs out exactly at the end of the window. At 14.4 a 30-day budget is gone in about two days, which is why the Fast preset pages at 14.4x over the last hour. A window with no traffic burns nothing.",
  },
  {
    q: "What is the difference between an SLI, an SLO and an SLA?",
    a: "The SLI is the measurement, the share of good events, such as the requests that answered below 500. The SLO is the target you hold it to over a window, such as 99.9% over 30 days. An SLA is a contract with your customers that usually names a penalty, and Traceway tracks the SLOs you set to keep that promise.",
  },
  {
    q: "Which indicators can I build an SLO on?",
    a: "Backend projects get endpoint availability or latency, any span filter (service, name, kind and exact attribute values), task success, monitor uptime, and metric slices held over or under a limit. Endpoints and tasks are promoted from spans, so a span SLO covers them too. Browser, Flutter, Android, iOS and React Native projects get crash-free sessions and performance objectives over client metrics such as LCP, INP or app start time.",
  },
  {
    q: "Does it work with OpenTelemetry?",
    a: "Yes. Endpoint, span and task SLOs are computed from the OpenTelemetry spans your services export over OTLP, and metric SLOs read the metrics you send the same way. Browser and mobile apps report their sessions and client metrics over OpenTelemetry as well. Monitor SLOs read the probes Traceway runs itself, so there is nothing new to instrument.",
  },
  {
    q: "How do I set up my first SLO?",
    a: "Open SLOs in a project, click New SLO, pick the indicator (an endpoint is the usual first one), and set the target and the window. Click Preview last 24h to check that events match, then save. Add an SLO Burn Rate rule with the Fast preset on the Alerts page so someone hears about a fast burn. The numbers appear within about a minute, and the history of the window fills in over the next few minutes.",
  },
  {
    q: "Does a breached SLO page anyone?",
    a: "It pages someone only through an alert rule. A breached SLO turns red in the list and counts in the sidebar badge, and a message or a page needs an SLO Burn Rate or SLO Budget Consumed rule. A slow leak never reaches the Fast preset's 14.4x, so add the Slow and Long presets and a Budget Consumed rule at 80%. Point a rule at an escalation channel to open an on-call page that the recovery resolves.",
  },
  {
    q: "What happens to the history when I change an SLO?",
    a: "Changing the target or the window keeps every bucket, since both are applied when the SLO is read. Changing what the indicator measures, or the slice length of a metric SLO, recomputes the history from your retained telemetry. The form warns you before you save, and the detail page says how much of the window is covered while the backfill runs.",
  },
  {
    q: "Does it work on the SQLite build?",
    a: "Yes. The worker computes per-minute (or per-slice) buckets on ClickHouse, SQLite and DuckDB alike, and every read sums buckets instead of scanning raw rows. Buckets are kept for 120 days, so a 90-day objective keeps its history where the raw telemetry retention is 30 days. Only the part of the window that is older than the retained telemetry on the day you create the SLO cannot be backfilled.",
  },
  {
    q: "Can an AI agent read my SLOs?",
    a: "Yes. A read token lists, opens, charts and previews SLOs through the traceway CLI (traceway slos) or the MCP server. An agent with a write token can also create, edit and delete them once the organization turns on Agent Access.",
  },
  {
    q: "How is Traceway different from Nobl9?",
    a: "Nobl9 is a dedicated SLO platform that reads its indicators from the monitoring tools you already run. Traceway computes SLOs from the spans, metrics, monitor probes and sessions it stores itself, so there is no data source to connect, and one click on an SLO opens the requests, spans or sessions behind a bad number. Its burn-rate alerts can page the same on-call schedules as every other Traceway alert.",
  },
  {
    q: "Do SLOs cost extra?",
    a: "No. SLOs come with every Traceway Cloud plan, the free one included. Cloud prices only exceptions and gigabytes ingested: Free has 10k exceptions and 1 GB a month, Premium is $24.99 a month for 1M exceptions and 150 GB, and there are no per-host or per-seat fees. Self-hosted Traceway is open source under the MIT license, with every feature and no license cost.",
  },
];
