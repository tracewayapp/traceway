import type { FaqEntry } from "@/components/faq-structured-data";

// The words of /product/stack-traces. Headings are one sentence split once: `grey` is the start of the
// sentence (with its trailing space), `ink` the payoff that renders inside <em>.

export type Split = { grey: string; ink: string };

export const STACK_HERO = {
  h1: { grey: "Thousands of the same exception ", ink: "become one issue and one alert." } as Split,
  sub: "Traceway strips IDs, addresses and paths from every stack trace before it groups it, so you read one issue instead of a page of duplicates. Browser and app errors also bring the replay of the seconds before them.",
  primary: { label: "Get Started", href: "https://docs.tracewayapp.com/learn/issues" },
  secondary: { label: "Try Traceway Cloud", href: "https://cloud.tracewayapp.com/register" },
  replaces: "Replaces Sentry",
};

export const STACK_ISSUES = {
  title: { grey: "Errors from your API, your web app and your phone apps ", ink: "land in one issue list." } as Split,
  description:
    "The organization view lists every project's issues in one table, each with its project, event count and a trend of the last 24 hours.",
};

export const STACK_GROUPING = {
  title: { grey: "The same bug lands in the same group ", ink: "on every server and for every user." } as Split,
  description:
    "Traceway computes its own fingerprint for every error by normalizing the stack trace and hashing what is left. Memory addresses, UUIDs, IPs, emails and numeric IDs become placeholders and dependency versions are removed, so runtime values never split a group. One root cause gives you one issue, and alerts key on the same hash: a new-issue alert fires once per real problem, and a regression alert means the failure you archived is back.",
  bullets: [
    "Hashes the error type without its message",
    "Leaves JavaScript function names out of the hash",
    "New-issue and regression alerts fire per group",
  ],
};

export const STACK_REPLAY = {
  title: { grey: "Browser and app errors come with ", ink: "the replay of the seconds before them." } as Split,
  description:
    "When the browser or app SDK catches an error, it uploads up to 30 seconds of replay with it, and the issue page plays that clip under the stack trace. Below the player you read the console lines, clicks and requests of the 10 minutes before, and a request row opens that request's trace across your backend.",
  bullets: [
    "Clip linked by exception and session ID",
    "Replay on iOS, Android, Flutter and React Native",
    "Click a log line to seek the replay",
    "Request rows open the backend trace",
  ],
};

export const STACK_SYMBOLICATION = {
  id: "symbolication",
  title: { grey: "Minified and obfuscated traces ", ink: "point at your own code the moment they arrive." } as Split,
  description:
    "Upload source maps, R8 mappings, dSYMs or Dart symbols once per build, and every error that build reports from then on shows your file names and line numbers. Traceway resolves each frame when the error arrives, before it groups the trace.",
  link: { label: "How the Symbolicator works", href: "/product/symbolication" },
};

export const STACK_CALL = {
  title: "Cancel your error tracker this month.",
  description:
    "Bring your noisiest error to a 30-minute call, and we will show you how Traceway groups, resolves and replays it.",
  docsHref: "https://docs.tracewayapp.com/learn/issues",
};

export const STACK_FAQ_TITLE = "Questions about error tracking";

export const STACK_FAQ: FaqEntry[] = [
  {
    q: "How does error grouping work?",
    a: "Traceway normalizes every stack trace before it hashes it. It keeps the error type and drops the message text, collapses absolute paths to file and line, removes dependency versions, and replaces memory addresses, UUIDs, IPs, emails and numeric IDs with placeholders. What is left is hashed with SHA-256 and cut to a 16-character fingerprint, so the same error lands in the same issue whatever runtime values it carried.",
  },
  {
    q: "Why does grouping matter for alerts?",
    a: "Alert rules key on the group. A New Issue rule fires the first time a fingerprint is seen, and an Error Regression rule fires when an issue you archived occurs again. Because the grouping is stable, a flood of duplicates sends one alert and a new failure still gets its own.",
  },
  {
    q: "How are issues sorted?",
    a: "The list sorts by when an issue was last seen or by its event count. Each row carries a trend of the last 24 hours so a spike stands out, and a regression alert tells you when an archived issue comes back.",
  },
  {
    q: "How does grouping handle different environments?",
    a: "Normalization removes what changes from one machine to the next: absolute file paths, IP addresses, the origins of URLs and dependency version suffixes. The same bug gets the same fingerprint whether it fired on one server or fifty, in staging or in production.",
  },
  {
    q: "Can I track frontend and mobile errors alongside the backend?",
    a: "Yes. Errors from browsers and from Flutter, React Native, iOS and Android apps sit next to your backend errors in the organization's issue list, and every project keeps its own list too. Browser and app errors bring a replay clip of the seconds before them, which the SDKs record by default. Source maps, R8 mappings, dSYMs and Dart symbols turn their frames back into your own files and lines.",
  },
  {
    q: "How is Traceway different from Sentry?",
    a: "Traceway groups, symbolicates and replays errors the way Sentry does, and the same tool also holds the traces, logs, metrics, monitors and on-call schedules around them. Backends report through OpenTelemetry instead of a vendor SDK. Traceway is MIT licensed, so you can run it yourself for free or use Traceway Cloud.",
  },
  {
    q: "Does Traceway capture exceptions from OpenTelemetry?",
    a: "Yes. Every backend reports to Traceway through OpenTelemetry, and an exception recorded as a span event or as an exception log record becomes an occurrence of an issue. It keeps its trace ID, so the issue links to the request or task that threw it. Browser and mobile apps use the Traceway SDK for their platform, which is built on OpenTelemetry too.",
  },
  {
    q: "How do I set up error tracking?",
    a: "Create a project in Traceway and copy its token from the Connection page. Point your backend's OpenTelemetry exporter at Traceway with that token, and add the Traceway SDK to your browser or mobile app. The traceway-setup skill can do both from your coding agent and check that the first errors arrive.",
  },
  {
    q: "Is Traceway free to self-host?",
    a: "Yes. Traceway is MIT licensed, and a server you run yourself has no license key and no exception quota. It runs as a single binary on SQLite or DuckDB, or on PostgreSQL and ClickHouse when you need more than one instance.",
  },
  {
    q: "How much does error tracking cost on Traceway Cloud?",
    a: "The Starter plan is free and includes 10k exceptions and 1 GB of ingested data a month. Premium costs $24.99 a month for 1M exceptions and 150 GB, with optional overage at $0.25 per GB. You pay for exceptions and data, never per host or per seat.",
  },
  {
    q: "How long does Traceway keep errors?",
    a: "On Traceway Cloud, exceptions and session replays are kept while the project exists. A self-hosted server on ClickHouse keeps exceptions until you delete them. The single-binary SQLite and DuckDB builds delete telemetry older than 30 days by default, which SQLITE_RETENTION_DAYS or DUCKDB_RETENTION_DAYS changes.",
  },
  {
    q: "How are app crashes, ANRs and hangs grouped?",
    a: "The Android and iOS SDKs report native crashes, ANRs, app hangs and watchdog terminations as their own issue types. Traceway groups each one by its type and the top five frames from your app's own code, because the system frames and addresses below them change from one device or OS build to the next. When no frame comes from your app, it uses the top five frames.",
  },
];
