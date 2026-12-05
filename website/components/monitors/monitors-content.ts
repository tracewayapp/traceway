// The words of /product/monitors. Facts are checked against docs/pages/learn/monitors.mdx and incidents.mdx,
// backend/app/synthetics and the Traceway Cloud plan limits on the pricing card.

/** A two-tone heading: one sentence, the grey start and its payoff in ink. */
export type Split = { grey: string; ink: string };

export type MonitorsSectionKey = "probes" | "playwright" | "evidence" | "status" | "timeline" | "postmortem" | "paging";

export type MonitorsSection = {
  title: Split;
  description: string;
  bullets: string[];
};

export type MonitorsFaqItem = { q: string; a: string };

export const MONITORS_DOCS = "https://docs.tracewayapp.com/learn/monitors";

export const MONITORS_HERO = {
  title: { grey: "Monitors check your site from outside,", ink: "even when your traces have gone quiet." } satisfies Split,
  sub: "Traces and logs only exist while requests arrive. A monitor sends its own on a schedule, as often as every 30 seconds: an HTTP request, a TCP connect or a full Playwright browser flow. You hear that the site is down before a user tells you, in the same tool that already holds the stack trace.",
  buttons: [
    { label: "Read the Docs", href: MONITORS_DOCS, primary: true },
    { label: "Try Traceway Cloud", href: "https://cloud.tracewayapp.com/register", primary: false },
  ],
  replaces: "Replaces Pingdom · Uptime Kuma · Statuspage · incident.io",
};

export const MONITORS_SECTIONS: Record<MonitorsSectionKey, MonitorsSection> = {
  probes: {
    title: { grey: "Probe a URL, a port", ink: "or a user journey in a real browser." },
    description:
      "An HTTP monitor sends the request you would build in Postman, with its method, headers, auth and body, and checks the status code, the response body by substring or regex, the response time and the days left on the TLS certificate. A TCP monitor covers databases, SMTP and anything else that does not speak HTTP. Every monitor runs on an interval from 30 seconds to 24 hours, with a timeout and a failure threshold, so one flaky probe never wakes anyone at 3am.",
    bullets: [
      "Check status, body text, latency and TLS expiry",
      "TCP probes with TLS, payload and expected reply",
      "Down after N failed probes in a row",
      "Uptime and average latency over 30 days",
    ],
  },
  playwright: {
    title: { grey: "Your uptime probe can be", ink: "a Playwright test of your checkout." },
    description:
      "Write a full @playwright/test spec of up to 100 KB in the editor on the monitor itself, and Traceway runs it in headless Chromium on the monitor's schedule. A login flow or a checkout journey becomes your availability check, so 'up' means your users can still do what they came to do. A load balancer that answers 200 in front of a broken checkout no longer passes as up.",
    bullets: [
      "Full @playwright/test specs with syntax highlighting",
      "Scripts see only the monitor's own variables",
      "Runs on Cloud, the :browser image or runners",
      "Runners need no inbound ports",
    ],
  },
  evidence: {
    title: { grey: "When a monitor goes down,", ink: "its page already shows you why." },
    description:
      "A failed browser run stores its failure screenshot and the Playwright output, and both open from the run's row in the history. The monitor page shows availability, a latency chart, every probe with its status code and error, and the monitor's incidents, so whoever responds reads what failed before they open a terminal.",
    bullets: [
      "Screenshot and Playwright output per failed run",
      "Latency, status code and error per probe",
      "Incidents open and resolve on their own",
      "Overdue runs are recorded as missed",
    ],
  },
  status: {
    title: { grey: "Your users see uptime", ink: "from the same monitors that page your team." },
    description:
      "Publish the uptime of the monitors you pick on a public status page with 90 days of daily availability, the incident history, your title and your logo, and no login for anyone who opens it. To serve it from your own domain, point a CNAME at a self-hosted instance, or on Traceway Cloud frame the page from a small HTML file on that domain. Visitors see availability only, and latency numbers and probe errors stay inside Traceway.",
    bullets: [
      "At /status/your-slug or your own domain",
      "90 days of daily bars and incidents",
      "Your title, description and logo",
      "Refreshes itself every minute",
    ],
  },
  timeline: {
    title: { grey: "Incidents open and resolve by themselves,", ink: "and you write what your users read." },
    description:
      "A monitor that goes down opens an incident with an Investigating entry, and its recovery adds the Resolved entry and closes it. The public story is yours to tell: rename the incident to something your users understand, and post Identified, Monitoring and Update entries while you work. Outages the monitors missed can be recorded by hand and backdated, and they never change a monitor's uptime numbers.",
    bullets: [
      "Opens and resolves with the monitor",
      "Five update statuses, from Investigating to Resolved",
      "Record missed outages by hand",
      "Probe errors never reach the public page",
    ],
  },
  postmortem: {
    title: { grey: "Write the post-mortem from the incident", ink: "and find it again next time." },
    description:
      "When the outage is over, the incident's Write post-mortem button starts a document that is already linked to it, in a WYSIWYG editor that also shows the raw Markdown and takes tags. Post-mortems stay internal to the project, search matches their titles, content and tags, and an activity log records every edit, so the next time something similar breaks, last time's fix is one search away.",
    bullets: [
      "Edit as rich text or raw Markdown",
      "One post-mortem per incident, with tags",
      "Search titles and content, filter by tag",
      "An activity log of who changed what",
    ],
  },
  paging: {
    title: { grey: "A down monitor pages your on-call,", ink: "and its recovery resolves the page." },
    description:
      "One Monitor Down rule covers every monitor in the project, including the ones you add later, and sends a message to a channel such as Slack or opens a real page through your on-call escalation policy. Each monitor opens one page however often it fails, a re-fire never restarts the escalation clock, and the page resolves itself when the monitor recovers, so a blip at night that clears on its own never needs a human.",
    bullets: [
      "One rule covers every monitor, even new ones",
      "An escalation channel opens an on-call page",
      "Recovery resolves the page or sends the all-clear",
      "Alerts carry the monitor and last error",
    ],
  },
};

export const MONITORS_CLOSE = {
  title: "Cancel your uptime tool this month.",
  description:
    "Bring the checks your uptime tool runs today to a 30-minute call, and we will show you each one as a Traceway monitor.",
  docsHref: MONITORS_DOCS,
};

export const MONITORS_FAQ_TITLE = "Questions about monitors";

// Plain strings only: the same items feed the FAQ list and the FAQPage structured data.
export const MONITORS_FAQ: MonitorsFaqItem[] = [
  {
    q: "Do I still need UptimeRobot or Pingdom?",
    a: "You do not need them for uptime checks. Traceway runs HTTP, TCP and real-browser probes with a failure threshold, keeps the incident history, publishes status pages on your own domain and pages a rotating on-call schedule. The monitor, the alert, the trace and the stack trace live in one tool, so you learn that the site is down and why it went down in the same place.",
  },
  {
    q: "Where do browser checks run?",
    a: "On Traceway Cloud they run for you, with nothing to install. On a self-hosted instance the operator decides: the :browser Docker image runs them inside the container with Chromium included, any other deployment can install Node and a Playwright harness next to the backend, or traceway-runner machines can claim the runs over an outbound long-poll. Scripts always run with an allowlisted environment and never see your server's secrets.",
  },
  {
    q: "Does Traceway cover incident management, or just detection?",
    a: "It covers the whole lifecycle. Monitors open and resolve incidents on their own, you give them public titles and post Investigating, Identified, Monitoring, Update and Resolved entries while you work, and outages the probes missed can be recorded by hand. Afterwards you write the internal post-mortem in a WYSIWYG Markdown editor, tag it, link it to the incident and find it again by searching titles, content and tags. That replaces a status page service, an incident tracker and a post-mortem wiki.",
  },
  {
    q: "What stops one slow probe from marking my site down?",
    a: "The failure threshold does. A monitor turns down only after the configured number of failed probes in a row, 2 by default and up to 10, and only that change alerts. One successful probe turns it back up, which sends the recovery notice or resolves the on-call page.",
  },
  {
    q: "What happens if my Traceway instance is down?",
    a: "The uptime history shows that time as a gap with no data, so it never claims 100% for hours nobody checked. Runs wait in a durable queue, and a run that is not picked up within its window, the monitor's interval capped at five minutes, is recorded as missed and never runs late. Missed runs leave the monitor's status alone and are left out of the uptime number, because a stale answer to 'is it up' is worse than none.",
  },
  {
    q: "Can the status page live on my own domain?",
    a: "Yes. On a self-hosted instance, set the custom domain on the status page, point a CNAME at your Traceway instance and serve TLS for that hostname at your reverse proxy, and visitors to that host see only the status page. On Traceway Cloud, host a small HTML file on your domain that shows the status page in a full-window iframe. Either way the page carries no Traceway branding beyond a Powered by Traceway line in its footer.",
  },
  {
    q: "Is any of this gated behind a paid plan?",
    a: "None of it is. Self-hosted Traceway is open source under the MIT license, with every monitor type, status pages and alerting included. On Traceway Cloud, HTTP, TCP and browser monitors and status pages are part of every plan, and the plan only sets how many monitors you can create: 5 on the free Starter plan, 200 on Premium and a custom number on Enterprise.",
  },
  {
    q: "How do I set up uptime monitoring in Traceway?",
    a: "Open Monitors in a project, click New Monitor, enter the URL, and describe a healthy answer on the Expected results tab. Then add one Monitor Down rule under Alerts so a person hears about outages, and publish a status page from the Status Pages tab if your users should see the uptime too. The first probe runs within about 15 seconds.",
  },
  {
    q: "How often can a monitor check my site?",
    a: "A monitor runs as often as every 30 seconds or as rarely as once a day, and every minute is the default. Each probe gets a timeout from 1 to 120 seconds, and the monitor turns down after 1 to 10 failed probes in a row. With the defaults, a real outage shows as down about a minute after the first failed probe.",
  },
  {
    q: "Can Traceway warn me before my SSL certificate expires?",
    a: "Yes. Set Min TLS days remaining on an HTTP monitor, and its probe fails once the certificate has fewer days left than that, so your Monitor Down rule alerts you while there is still time to renew. A TCP monitor with Use TLS turned on checks the same for mail servers, databases and any other TLS port.",
  },
  {
    q: "Can monitors check services on a private network?",
    a: "On a self-hosted instance they can: private and LAN targets are allowed unless the operator sets SYNTHETICS_ALLOW_PRIVATE_TARGETS=false, and HTTP probes honor HTTP_PROXY and HTTPS_PROXY on instances that reach the internet through a proxy. On Traceway Cloud, monitors can only target public addresses.",
  },
  {
    q: "How do I keep monitor traffic out of Google Analytics?",
    a: "HTTP monitors run no JavaScript, so a client-side analytics tag never fires for them, and every HTTP probe sends the header X-Traceway-Synthetics: 1 and the user agent Traceway-Synthetics/1.0 for your server and access logs to match on. Browser monitors run a real Chromium, so add the X-Traceway-Synthetics header for your own origin in the script and leave the analytics snippet out when it is present, or block the analytics requests from the script.",
  },
  {
    q: "Who can create monitors and status pages?",
    a: "Every member of the organization can see monitors, their run history and their incidents. Anyone with write access to the project, which is every role except readonly, can create, edit, pause, delete and run monitors, add the Monitor Down rule and write post-mortems. Status pages, incident titles and public updates are managed by organization owners and admins, because everything on them is public.",
  },
  {
    q: "How long does Traceway keep monitor history?",
    a: "Traceway Cloud keeps run results for 90 days, the same 90 days a public status page shows as one bar per day. A self-hosted instance keeps them as long as its other telemetry: 90 days on ClickHouse, and 30 days by default on SQLite and DuckDB, set by SQLITE_RETENTION_DAYS or DUCKDB_RETENTION_DAYS. The uptime and average latency in the monitor list always cover the last 30 days.",
  },
];
