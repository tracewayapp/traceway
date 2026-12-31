import assert from "node:assert/strict";
import { randomBytes } from "node:crypto";
import { mkdir } from "node:fs/promises";
import { resolve } from "node:path";

const playwright = await import(
  process.env.PLAYWRIGHT_MODULE ??
    "../shop/traffic/node_modules/playwright/index.mjs"
);
const { chromium, devices } = playwright.chromium
  ? playwright
  : playwright.default;

const output = resolve(process.argv[2] ?? "../organization-explore");
await mkdir(output, { recursive: true });
const backend = process.env.ORG_EXPLORE_BACKEND ?? "http://localhost:8082";
const dashboard = process.env.ORG_EXPLORE_DASHBOARD ?? "http://localhost:5180";
const apiBase = `${backend}/api`;

const auth = await fetch(`${apiBase}/login`, {
  method: "POST",
  headers: { "Content-Type": "application/json" },
  body: JSON.stringify({ email: "admin@localhost.com", password: "admin" }),
});
assert(auth.ok, "login failed");
const { token, projects, organizations } = await auth.json();
const organizationId = organizations[0].id;
async function api(path, body, method = body ? "POST" : "GET") {
  const response = await fetch(`${apiBase}${path}`, {
    method,
    headers: {
      Authorization: `Bearer ${token}`,
      "Content-Type": "application/json",
    },
    body: body ? JSON.stringify(body) : undefined,
  });
  const text = await response.text();
  assert(response.ok, `${path}: ${response.status} ${text}`);
  return text ? JSON.parse(text) : null;
}
const projectNamed = (name, key) => {
  const project = projects.find((p) => p.name === name);
  assert(project, `the embedded demo's ${name} project is missing`);
  return { id: project.id, name, key };
};
const shop = projectNamed("Shoply Storefront", "shop-dev-token");
const gateway = projectNamed("Backend API", "backend-dev-token");
const orders = projectNamed("Traceway Monitoring", "monitoring-dev-token");

// What the run sends: a checkout from the shop through the gateway to the orders service, the same one failing at the
// payment provider, a request that stays in the gateway, and log lines of all three.
const run = randomBytes(3).toString("hex");
const service = {
  shop: `shop-${run}`,
  gateway: `gateway-${run}`,
  orders: `orders-${run}`,
};
const database = `pg-${run}.test`;
const payments = `payments-${run}.test`;
const route = `/api/checkout-${run}`;
const hex = (bytes) => randomBytes(bytes).toString("hex");
const nanos = (ms) => String(BigInt(Math.round(ms)) * 1_000_000n);
const attributes = (values) =>
  Object.entries(values).map(([key, value]) => ({
    key,
    value:
      typeof value === "number"
        ? { intValue: String(value) }
        : { stringValue: value },
  }));

async function send(signal, project, body) {
  const response = await fetch(`${apiBase}/otel/v1/${signal}`, {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      Authorization: `Bearer ${project.key}`,
    },
    body: JSON.stringify(body),
  });
  assert(response.ok, `${signal} of ${project.name}: ${response.status}`);
}
const sendSpans = (project, name, spans) =>
  send("traces", project, {
    resourceSpans: [
      {
        resource: { attributes: attributes({ "service.name": name }) },
        scopeSpans: [{ scope: { name: "e2e" }, spans }],
      },
    ],
  });
const sendLogs = (project, name, lines) =>
  send("logs", project, {
    resourceLogs: [
      {
        resource: { attributes: attributes({ "service.name": name }) },
        scopeLogs: [
          {
            scope: { name: "e2e" },
            logRecords: lines.map((line) => ({
              timeUnixNano: nanos(line.at),
              severityNumber: line.severity ?? 9,
              severityText: line.severity === 17 ? "ERROR" : "INFO",
              body: { stringValue: line.body },
              traceId: line.traceId,
              spanId: line.spanId,
            })),
          },
        ],
      },
    ],
  });

const CLIENT = 3,
  SERVER = 2;
const span = (traceId, parent, name, kind, start, dur, attrs, failed) => ({
  traceId,
  spanId: hex(8),
  parentSpanId: parent?.spanId,
  name,
  kind,
  startTimeUnixNano: nanos(start),
  endTimeUnixNano: nanos(start + dur),
  attributes: attributes(attrs),
  status: failed ? { code: 2, message: "payment declined" } : {},
});

async function checkout(at, failed) {
  const traceId = hex(16);
  const status = { "http.response.status_code": failed ? 502 : 200 };
  const request = { "http.request.method": "POST", ...status };
  const tap = span(
    traceId,
    null,
    `POST ${route}`,
    CLIENT,
    at,
    900,
    { ...request, "url.path": route },
    failed,
  );
  const entry = span(
    traceId,
    tap,
    `POST ${route}`,
    SERVER,
    at + 50,
    800,
    { ...request, "http.route": route },
    failed,
  );
  const query = span(
    traceId,
    entry,
    "SELECT carts",
    CLIENT,
    at + 60,
    20,
    { "db.system.name": "postgresql", "server.address": database },
    false,
  );
  const payment = span(
    traceId,
    entry,
    `POST ${payments}`,
    CLIENT,
    at + 100,
    300,
    { ...request, "server.address": payments },
    failed,
  );
  const gatewaySpans = [entry, query, payment];
  let accepted = null;
  if (!failed) {
    const call = span(
      traceId,
      entry,
      "POST orders",
      CLIENT,
      at + 420,
      200,
      { ...request, "server.address": "orders.internal" },
      false,
    );
    gatewaySpans.push(call);
    accepted = span(
      traceId,
      call,
      `POST /internal/orders-${run}`,
      SERVER,
      at + 440,
      160,
      { ...request, "http.route": `/internal/orders-${run}` },
      false,
    );
    await sendSpans(orders, service.orders, [accepted]);
  }
  await sendSpans(shop, service.shop, [tap]);
  await sendSpans(gateway, service.gateway, gatewaySpans);
  return { traceId, at, tap, entry, query, payment, accepted };
}

const now = Date.now();
const good = await checkout(now - 60_000, false);
const bad = await checkout(now - 40_000, true);
const alone = { traceId: hex(16), at: now - 30_000 };
await sendSpans(gateway, service.gateway, [
  span(
    alone.traceId,
    null,
    `GET /health-${run}`,
    SERVER,
    alone.at,
    5,
    { "http.request.method": "GET", "http.route": `/health-${run}` },
    false,
  ),
]);
const LINES = 55;
await sendLogs(
  gateway,
  service.gateway,
  Array.from({ length: LINES }, (_, i) => ({
    at: now - 120_000 + i * 100,
    body: `cart ${i} loaded ${run}`,
  })),
);
await sendLogs(gateway, service.gateway, [
  {
    at: now - 39_500,
    severity: 17,
    body: `payment declined ${run}`,
    traceId: bad.traceId,
    spanId: bad.entry.spanId,
  },
]);
await sendLogs(shop, service.shop, [
  { at: now - 39_000, severity: 17, body: `checkout failed ${run}` },
  { at: now - 59_000, body: `checkout done ${run}` },
]);
await sendLogs(orders, service.orders, [
  { at: now - 59_500, body: `order accepted ${run}`, traceId: good.traceId },
]);
async function until(check, label, timeout = 20_000) {
  const deadline = Date.now() + timeout;
  for (;;) {
    const value = await check().catch(() => null);
    if (value) return value;
    assert(Date.now() < deadline, `timed out waiting for ${label}`);
    await new Promise((done) => setTimeout(done, 250));
  }
}
const overview = `/organizations/${organizationId}/overview`;
const range = {
  fromDate: new Date(now - 3600_000).toISOString(),
  toDate: new Date(now + 600_000).toISOString(),
};
const pagination = { page: 1, pageSize: 20 };
await until(
  async () =>
    (
      await api(`${overview}/traces`, {
        ...range,
        scope: "all",
        search: run,
        pagination,
      })
    ).pagination.total === 3,
  "the traces to be stored",
);
await until(
  async () =>
    (await api(`${overview}/logs`, { ...range, search: run, pagination }))
      .pagination.total ===
    LINES + 4,
  "the logs to be stored",
);
const browser = await chromium.launch({
  headless: true,
  executablePath: process.env.CHROMIUM_PATH || undefined,
  args: ["--disable-gpu"],
});
const problems = [];
const pages = [];
process.on("uncaughtException", async (error) => {
  console.error(error, problems);
  await Promise.allSettled(
    pages.map((page, i) => {
      console.error("Failed on", page.url());
      return page.screenshot({ path: resolve(output, `failed-${i}.png`) });
    }),
  );
  process.exit(1);
});
// A name left empty is refused on purpose, and the browser logs the refusal.
let expectRefusal = false;
async function session(options, theme) {
  const context = await browser.newContext({ timezoneId: "UTC", ...options });
  context.setDefaultTimeout(10_000);
  if (theme)
    await context.addInitScript(
      (value) => localStorage.setItem("traceway_theme", value),
      theme,
    );
  const page = await context.newPage();
  pages.push(page);
  page.on("pageerror", (error) => problems.push(error.message));
  page.on("console", (message) => {
    if (message.type() !== "error") return;
    if (expectRefusal && message.text().includes("422")) return;
    // Every tap on a control with a tooltip logs this: tooltip-trigger.svelte prevents a passive touchstart.
    if (message.text().startsWith("Unable to preventDefault inside passive"))
      return;
    problems.push(`${page.url()}: ${message.text()}`);
  });
  await page.goto(`${dashboard}/login`);
  await page.fill('input[type="email"]', "admin@localhost.com");
  await page.fill('input[type="password"]', "admin");
  await page.click('button[type="submit"]');
  await page.waitForURL((url) => !url.pathname.startsWith("/login"));
  return page;
}
const orgUrl = (path, params = {}) =>
  `${dashboard}/organization${path}?${new URLSearchParams({ organizationId: String(organizationId), ...params })}`;
const shot = async (page, name) => {
  await page.waitForTimeout(300);
  await page.screenshot({ path: resolve(output, `${name}.png`) });
  console.log("Screenshot", name);
};
const noSidewaysScroll = async (page, label) => {
  const extra = await page.evaluate(
    () => document.documentElement.scrollWidth - window.innerWidth,
  );
  assert(extra <= 0, `${label}: the page scrolls sideways by ${extra}px`);
};
const titled = (page, title) =>
  page.locator('[data-slot="page-title"]', { hasText: title }).waitFor();
const counted = (locator, count, label) =>
  until(async () => (await locator.count()) === count, `${count} ${label}`);
const step = (name) => console.log("Checked", name);

const desk = await session({ viewport: { width: 1440, height: 1000 } });

// The sidebar leads to every page and marks the one that is open.
await desk.goto(orgUrl(""));
for (const [name, path] of [
  ["Traces", "/traces"],
  ["Logs", "/logs"],
  ["Dashboards", "/dashboards"],
  ["Service Map", "/service-map"],
]) {
  const link = desk
    .locator('[data-slot="sidebar"]')
    .getByRole("button", { name, exact: true });
  await link.click();
  await desk.waitForURL((url) => url.pathname === `/organization${path}`);
  await titled(desk, name);
  assert.equal(await link.getAttribute("data-active"), "true");
}
step("the sidebar links");

// Logs
const rows = desk.getByTestId("org-log-row");
const chips = desk.getByRole("group", { name: "Show one project" });
const chip = (name) => chips.getByRole("button", { name });
await desk.goto(orgUrl("/logs", { preset: "60m" }));
await rows.first().waitFor();
await desk.getByPlaceholder("Search the logs of every project...").fill(run);
await desk.getByRole("button", { name: "Go", exact: true }).click();
await chip(`All projects ${LINES + 4}`).waitFor();
await chip(`Shoply Storefront 2`).waitFor();
await chip(`Backend API ${LINES + 1}`).waitFor();
await chip(`Traceway Monitoring 1`).waitFor();
await counted(rows, 50, "log rows on the first page");
await rows.first().getByText(`checkout failed ${run}`).waitFor();
await rows.first().getByText("Shoply Storefront").waitFor();
await shot(desk, "logs");
await desk.getByRole("button", { name: /next/i }).click();
await counted(rows, LINES + 4 - 50, "log rows on the second page");
await chip("Shoply Storefront").click();
await counted(rows, 2, "log rows of the shop");
await chip(`All projects ${LINES + 4}`).waitFor();
await desk.reload();
await counted(rows, 2, "log rows of the shop after a reload");
await desk.goBack();
await until(async () => (await rows.count()) > 2, "Back to show every project");
await desk.getByRole("button", { name: "Level", exact: true }).click();
await desk.getByRole("option", { name: "Error and worse" }).click();
await desk.getByRole("button", { name: "Go", exact: true }).click();
await counted(rows, 2, "failed log rows");
await rows.filter({ hasText: `payment declined ${run}` }).click();
const projectLogs = desk.getByRole("link", { name: "Open in Backend API" });
assert.match(await projectLogs.getAttribute("href"), /\/logs\?projectId=/);
await shot(desk, "logs-open");
await desk.getByRole("link", { name: "View Trace" }).click();
await desk.waitForURL((url) => url.pathname === `/spans/${bad.traceId}`);
await titled(desk, "Trace");
await desk.goBack();
await desk.waitForURL((url) => url.pathname === "/organization/logs");
await rows.filter({ hasText: `payment declined ${run}` }).click();
await projectLogs.click();
await desk.waitForURL((url) => url.pathname === "/logs");
await desk.getByText(`payment declined ${run}`).first().waitFor();
step("logs");

// Traces
const traces = desk.getByTestId("org-trace-row");
await desk.goto(orgUrl("/traces", { preset: "60m" }));
await titled(desk, "Traces");
await desk.getByPlaceholder("Search by request name...").fill(run);
await desk.getByRole("button", { name: "Go", exact: true }).click();
await counted(traces, 2, "traces across projects");
assert.equal(await desk.getByLabel("Failed", { exact: true }).count(), 1);
await shot(desk, "traces");
await chip("Traceway Monitoring").click();
await counted(traces, 1, "traces through the orders service");
await chip("All projects").click();
await counted(traces, 2, "traces across projects again");
await desk.getByRole("button", { name: "Several projects" }).click();
const filters = desk.getByRole("dialog");
await filters.getByRole("button", { name: "Projects" }).click();
await desk.getByRole("option", { name: "Any number of projects" }).click();
await filters.getByRole("button", { name: "Apply" }).click();
await counted(traces, 3, "traces of any number of projects");
await desk.getByRole("button", { name: "Duration", exact: true }).click();
await until(
  async () => (await traces.last().innerText()).includes(`/health-${run}`),
  "the shortest trace to come last",
);
await traces.filter({ hasText: route }).last().click();
await desk.waitForURL((url) => url.pathname.startsWith("/spans/"));
step("traces");

const traceUrl = (trace, project) =>
  `${dashboard}/spans/${trace.traceId}?${new URLSearchParams({ at: new Date(trace.at).toISOString(), projectId: project.id })}`;

// Service map
const node = (page, name) => page.locator(`[data-node="${name}"]`);
await desk.goto(orgUrl("/service-map", { preset: "60m" }));
for (const name of [...Object.values(service), database, payments])
  await node(desk, name).waitFor();
await node(desk, service.shop).getByText("2 calls").waitFor();
await node(desk, payments).getByText("50% failed").waitFor();
await node(desk, service.gateway).click();
await desk.getByText(`Connections of ${service.gateway}`).waitFor();
const connections = desk.getByTestId("org-map-connection");
await counted(connections, 4, "connections of the gateway");
await connections
  .filter({ hasText: service.orders })
  .getByText("1 call")
  .waitFor();
await shot(desk, "service-map");
const dots = desk.getByTestId("service-map-packets");
const drawnAs = (style) =>
  desk.locator(`[data-testid="service-map"][data-style="${style}"]`).waitFor();
const picture = () => dots.evaluate((canvas) => canvas.toDataURL());
const before = await picture();
await desk.waitForTimeout(300);
assert.notEqual(await picture(), before, "the dots do not move");
await desk.getByRole("button", { name: "Tiles", exact: true }).click();
await drawnAs("tiles");
await desk.locator(`[data-node="${payments}"][data-tone="failed"]`).waitFor();
assert.equal(
  await node(desk, service.gateway).getAttribute("aria-pressed"),
  "true",
  "the tiles lost the chosen service",
);
await shot(desk, "service-map-tiles");
await desk.getByRole("button", { name: "Pause Traffic" }).click();
await counted(dots, 0, "dots of a paused map");
await desk.reload();
await node(desk, service.gateway).waitFor();
await drawnAs("tiles");
await counted(dots, 0, "dots after a reload");
await desk.goto(traceUrl(good, orders));
await node(desk, service.gateway).waitFor();
await drawnAs("tiles");
await desk.getByRole("button", { name: "Play Traffic" }).click();
await counted(dots, 1, "dots of a trace");
await desk.getByRole("button", { name: "Cards", exact: true }).click();
await drawnAs("cards");
await desk.goto(orgUrl("/service-map", { preset: "60m" }));
await node(desk, service.gateway).click();
await desk.getByRole("link", { name: "View Traces" }).click();
await desk.waitForURL((url) => url.pathname === "/organization/traces");
await counted(traces, 3, "traces through the gateway");
step("the service map");

// Dashboards
const dashboardName = `Checkout ${run}`;
await desk.goto(orgUrl("/dashboards"));
await desk.getByRole("button", { name: "New Dashboard" }).first().click();
const dialog = desk.getByRole("alertdialog");
const create = dialog.getByRole("button", { name: "New Dashboard" });
expectRefusal = true;
const [refused] = await Promise.all([
  desk.waitForResponse(
    (response) =>
      response.url().includes("/api/dashboards") &&
      response.request().method() === "POST",
  ),
  create.click(),
]);
assert.equal(refused.status(), 422);
await dialog.getByRole("alert").waitFor();
expectRefusal = false;
await dialog.locator("#org-dashboard-name").fill(dashboardName);
for (const project of [gateway, orders]) {
  const box = dialog.getByRole("checkbox", { name: project.name });
  if ((await box.getAttribute("aria-checked")) !== "true") await box.click();
}
await shot(desk, "dashboards-new");
const [answer] = await Promise.all([
  desk.waitForResponse(
    (response) =>
      response.url().includes("/api/dashboards") &&
      response.request().method() === "POST" &&
      response.ok(),
  ),
  create.click(),
]);
const created = await answer.json();
try {
  await desk.waitForURL((url) => url.pathname === "/dashboards");
  await desk.getByText(dashboardName).first().waitFor();
  await desk.goto(orgUrl("/dashboards"));
  await desk.getByPlaceholder("Find a dashboard...").fill(run);
  const cards = desk.getByTestId("org-dashboard-card");
  await counted(cards, 1, "dashboards with the name of the run");
  await cards.getByText("Backend API").waitFor();
  await cards.getByText("Traceway Monitoring").waitFor();
  await cards.getByRole("link", { name: dashboardName }).click();
  await desk.waitForURL((url) => url.pathname === "/dashboards");
  await desk.getByText(dashboardName).first().waitFor();
} finally {
  await api(
    `/dashboards/${created.id}?projectId=${gateway.id}`,
    undefined,
    "DELETE",
  );
}
await desk.goto(orgUrl("/dashboards"));
await desk.getByTestId("org-dashboard-card").first().waitFor();
assert.equal(
  await desk.getByText(dashboardName).count(),
  0,
  "the run's dashboard is deleted",
);
await shot(desk, "dashboards");
step("dashboards");

// The service map of a trace
const map = desk.getByTestId("service-map");
const opened = desk.getByTestId("span-details");
await desk.goto(traceUrl(good, orders));
for (const name of [...Object.values(service), database, payments])
  await node(desk, name).waitFor();
await node(desk, service.shop).getByText("Starts here").waitFor();
assert.equal(await map.getByText("Starts here").count(), 1);
await node(desk, service.orders).click();
await opened.getByText(`POST /internal/orders-${run}`).first().waitFor();
await shot(desk, "trace-map");
await map
  .getByRole("button", { name: `${service.gateway} to ${database}` })
  .click();
await opened
  .getByText(/SELECT/)
  .first()
  .waitFor();
await desk.goto(traceUrl(bad, shop));
await node(desk, payments).getByText("100% failed").waitFor();
assert.equal(await node(desk, service.orders).count(), 0);
await shot(desk, "trace-map-failed");
await desk.goto(traceUrl(alone, gateway));
await desk.locator("[data-span-key]").first().waitFor();
await desk.waitForLoadState("networkidle");
assert.equal(await map.count(), 0, "a request that called nothing has no map");
step("the service map of a trace");

// Organization settings stay at the organization level, whichever way they are opened
const inOrganization = (url) =>
  url.pathname === "/settings" &&
  url.searchParams.get("organizationId") === String(organizationId) &&
  !url.searchParams.has("projectId");
const settingsShown = async (page) => {
  await page.waitForURL(inOrganization);
  await page.getByText("Organization Details").waitFor();
  assert(inOrganization(new URL(page.url())), page.url());
  assert(
    await page
      .getByTestId("project-picker-trigger")
      .getByText("Overview")
      .isVisible(),
    "the settings left the organization level",
  );
};
await desk.goto(orgUrl("/logs"));
await desk.getByTestId("project-picker-trigger").click();
await desk.getByTestId("project-picker-org-settings").first().click();
await settingsShown(desk);
await shot(desk, "settings");
const settingsItem = desk.getByTestId("sidebar-item-organization-settings");
assert.equal(
  await settingsItem
    .locator("[data-active]")
    .first()
    .getAttribute("data-active"),
  "true",
);
await desk.getByTestId("sidebar-item-traces").getByRole("button").click();
await desk.waitForURL((url) => url.pathname === "/organization/traces");
await settingsItem.getByRole("button").click();
await settingsShown(desk);
await desk.goto(`${dashboard}/settings?billing=success`);
await settingsShown(desk);
assert.equal(new URL(desk.url()).searchParams.get("billing"), "success");
await desk.goto(`${dashboard}/settings?projectId=${gateway.id}`);
await settingsShown(desk);
await desk.getByTestId("sidebar-version").waitFor();
await desk.getByTestId("user-menu-trigger").click();
await desk.getByTestId("user-menu").waitFor();
assert.doesNotMatch(await desk.getByTestId("user-menu").innerText(), /v\d+\./);
await shot(desk, "account-menu");
step("the organization settings");

// A phone in dark mode
const phone = await session({ ...devices["Pixel 7"] }, "dark");
await phone.goto(orgUrl("/logs", { preset: "60m", search: run }));
await phone.getByTestId("org-log-row").first().waitFor();
await phone
  .getByTestId("org-log-row")
  .first()
  .getByText(`checkout failed ${run}`)
  .waitFor();
await noSidewaysScroll(phone, "phone logs");
await shot(phone, "phone-logs");
await phone.getByRole("button", { name: "Open menu" }).tap();
await phone.getByRole("button", { name: "Service Map", exact: true }).tap();
await phone.waitForURL((url) => url.pathname === "/organization/service-map");
await phone.getByTestId("service-map").waitFor();
await noSidewaysScroll(phone, "phone service map");
await shot(phone, "phone-service-map");
await phone.getByRole("button", { name: "Tiles", exact: true }).tap();
await phone.getByTestId("service-map-tools").waitFor();
await noSidewaysScroll(phone, "phone service map tiles");
await shot(phone, "phone-service-map-tiles");
for (const [name, url, ready] of [
  [
    "phone-traces",
    orgUrl("/traces", { preset: "60m", search: run }),
    "[data-testid=org-trace-row]",
  ],
  [
    "phone-dashboards",
    orgUrl("/dashboards"),
    "[data-testid=org-dashboard-card]",
  ],
  ["phone-trace-map", traceUrl(good, shop), `[data-node="${service.shop}"]`],
]) {
  await phone.goto(url);
  await phone.locator(ready).first().waitFor();
  await noSidewaysScroll(phone, name);
  await shot(phone, name);
}

const picker = phone.getByTestId("project-picker");
const drawer = phone.locator('[data-mobile="true"]');
await phone.goto(orgUrl("/logs"));
await phone.getByTestId("mobile-project-picker").tap();
await picker.waitFor();
assert.equal(await drawer.count(), 0, "the project name opened the sidebar");
await shot(phone, "phone-picker");
await picker
  .getByTestId("project-picker-project")
  .filter({ hasText: gateway.name })
  .tap();
await phone.waitForURL(
  (url) => url.searchParams.get("projectId") === gateway.id,
);
await phone
  .getByTestId("mobile-project-picker")
  .filter({ hasText: gateway.name })
  .tap();
await picker.getByTestId("project-picker-org-settings").first().tap();
await phone.waitForURL(inOrganization);
await phone.getByText("Organization Details").waitFor();
await shot(phone, "phone-settings");
await phone.getByTestId("mobile-menu").tap();
await drawer.getByTestId("project-picker-trigger").tap();
await picker.getByTestId("project-picker-all-projects").tap();
await phone.waitForURL((url) => url.pathname === "/organization");
await drawer.waitFor({ state: "detached" });
await phone.getByTestId("mobile-menu").tap();
await drawer.getByTestId("sidebar-version").waitFor();
await drawer.getByTestId("user-menu-trigger").tap();
await phone.getByTestId("user-menu").waitFor();
await shot(phone, "phone-account-menu");
step("the phone");

await browser.close();
assert.deepEqual(problems, [], "the dashboard logged errors");
console.log("Organization pages E2E passed");
