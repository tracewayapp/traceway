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

const output = resolve(process.argv[2] ?? "../spanviewer");
await mkdir(output, { recursive: true });
const backend = process.env.SPAN_VIEWER_BACKEND ?? "http://localhost:8082";
const dashboard = process.env.SPAN_VIEWER_DASHBOARD ?? "http://localhost:5180";
const apiBase = `${backend}/api`;
const DEFAULTS = {
  layout: "tree",
  selfTime: false,
  breakdown: false,
  parentBox: false,
};

const auth = await fetch(`${apiBase}/login`, {
  method: "POST",
  headers: { "Content-Type": "application/json" },
  body: JSON.stringify({ email: "admin@localhost.com", password: "admin" }),
});
assert(auth.ok, "login failed");
const { token } = await auth.json();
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
const project = (await api("/projects")).find((p) => p.name === "Backend API");
assert(project, "the embedded demo's Backend API project is missing");

// Two traces of this run: a checkout crossing four services with a failed payment, and an AI agent.
const INTERNAL = 1,
  SERVER = 2,
  CLIENT = 3,
  PRODUCER = 4,
  CONSUMER = 5;
const run = randomBytes(3).toString("hex");
const route = `/api/e2e-checkout-${run}`;
const hex = (bytes) => randomBytes(bytes).toString("hex");
const S = (name, kind, start, dur, attrs = {}, children = [], more = {}) => ({
  name,
  kind,
  start,
  dur,
  attrs,
  children,
  ...more,
});
const sql = (statement, start, dur, more) =>
  S(
    statement.split(" ").slice(0, 3).join(" "),
    CLIENT,
    start,
    dur,
    { "db.system.name": "postgresql", "db.query.text": statement },
    [],
    { scope: "otelsql", ...more },
  );
const redis = (command, start, dur) =>
  S(
    command.split(" ")[0],
    CLIENT,
    start,
    dur,
    { "db.system.name": "redis", "db.query.text": command },
    [],
    { scope: "github.com/redis/go-redis/extra/redisotel" },
  );
const call = (url, status, start, dur, children) =>
  S(
    "POST",
    CLIENT,
    start,
    dur,
    {
      "http.request.method": "POST",
      "url.full": url,
      "http.response.status_code": status,
    },
    children,
    { scope: "otelhttp", error: status >= 500 },
  );
const serve = (path, status, start, dur, children, service) =>
  S(
    `POST ${path}`,
    SERVER,
    start,
    dur,
    {
      "http.request.method": "POST",
      "http.route": path,
      "http.response.status_code": status,
    },
    children,
    { scope: "otelgin", service, error: status >= 500 },
  );

const checkout = serve(
  route,
  200,
  0,
  600,
  [
    S("auth.verify_session", INTERNAL, 3, 24, { "auth.method": "cookie" }, [
      redis("GET session:9f2c41", 5, 7),
      sql("SELECT id, email FROM users WHERE id = $1", 13, 12),
    ]),
    S("cart.load", INTERNAL, 38, 52, { "cart.items": 3 }, [
      redis("GET cart:u_5521", 40, 5),
      sql("SELECT sku, qty FROM cart_items WHERE cart_id = $1", 47, 40),
    ]),
    call("http://orders-service/internal/orders", 200, 93, 467, [
      serve(
        "/internal/orders",
        200,
        96,
        460,
        [
          sql("INSERT INTO orders (customer_id) VALUES ($1)", 100, 40),
          call("http://payments-service/v1/charges", 502, 150, 300, [
            serve(
              "/v1/charges",
              502,
              154,
              292,
              [
                sql("INSERT INTO charges (order_id) VALUES ($1)", 160, 30, {
                  error: true,
                }),
              ],
              "payments-service",
            ),
          ]),
          S(
            "order.created publish",
            PRODUCER,
            460,
            15,
            { "messaging.system": "kafka" },
            [
              S(
                "order.created process",
                CONSUMER,
                480,
                110,
                { "messaging.system": "kafka" },
                [
                  sql(
                    "SELECT id, locale FROM customers WHERE id = $1",
                    485,
                    15,
                  ),
                ],
                { service: "worker-service", scope: "kotel" },
              ),
            ],
            { scope: "kotel" },
          ),
        ],
        "orders-service",
      ),
    ]),
    S("response.encode", INTERNAL, 565, 20, { "response.bytes": 1842 }),
  ],
  "api-gateway",
);
const genAi = (operation, name, start, dur, children = []) =>
  S(
    `${operation} ${name}`,
    INTERNAL,
    start,
    dur,
    { "gen_ai.operation.name": operation },
    children,
    { scope: "openai.agents" },
  );
const agent = genAi("invoke_agent", "support_agent", 0, 3000, [
  S("input_guard", INTERNAL, 20, 100, { "guardrail.name": "input_guard" }),
  genAi("chat", "claude-sonnet", 130, 970),
  genAi("execute_tool", "lookup_order", 1110, 490, [
    call("https://orders.internal/v1/orders/8841", 200, 1150, 350),
  ]),
  genAi("embeddings", "text-embedding-3", 1610, 90),
  genAi("chat", "claude-sonnet", 1710, 1190),
]);

const count = (node) => 1 + node.children.reduce((n, c) => n + count(c), 0);

async function emit(tree, startMs, defaultService) {
  const traceId = hex(16);
  const ids = new Map();
  const byScope = new Map();
  const walk = (node, parent, service) => {
    service = node.service ?? service;
    const spanId = hex(8);
    ids.set(node, spanId);
    const start = BigInt(Math.round((startMs + node.start) * 1e6));
    const span = {
      traceId,
      spanId,
      name: node.name,
      kind: node.kind,
      startTimeUnixNano: String(start),
      endTimeUnixNano: String(start + BigInt(Math.round(node.dur * 1e6))),
      attributes: Object.entries(node.attrs).map(([key, value]) => ({
        key,
        value:
          typeof value === "number"
            ? { intValue: String(value) }
            : { stringValue: String(value) },
      })),
      status: node.error
        ? { code: 2, message: "upstream failed" }
        : { code: 0 },
    };
    if (parent) span.parentSpanId = parent;
    const key = `${service}\n${node.scope ?? "app"}`;
    byScope.set(key, [...(byScope.get(key) ?? []), span]);
    for (const child of node.children) walk(child, spanId, service);
  };
  walk(tree, null, defaultService);
  const resources = new Map();
  for (const [key, spans] of byScope) {
    const [service, scope] = key.split("\n");
    resources.set(service, [
      ...(resources.get(service) ?? []),
      { scope: { name: scope, version: "1.0.0" }, spans },
    ]);
  }
  const response = await fetch(`${apiBase}/otel/v1/traces`, {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      Authorization: "Bearer backend-dev-token",
    },
    body: JSON.stringify({
      resourceSpans: [...resources].map(([service, scopeSpans]) => ({
        resource: {
          attributes: [
            { key: "service.name", value: { stringValue: service } },
          ],
        },
        scopeSpans,
      })),
    }),
  });
  assert(response.ok, `OTLP export: ${response.status}`);
  return { traceId, ids, at: new Date(startMs).toISOString() };
}

async function until(check, label, timeout = 30_000) {
  const deadline = Date.now() + timeout;
  for (;;) {
    const value = await check().catch(() => null);
    if (value) return value;
    assert(Date.now() < deadline, `timed out waiting for ${label}`);
    await new Promise((done) => setTimeout(done, 500));
  }
}

const startedAt = Date.now() - 20_000;
const web = await emit(checkout, startedAt, "api-gateway");
const ai = await emit(agent, startedAt + 2_000, "support-agent");
const scope = `projectId=${project.id}`;
const traceApi = (trace) =>
  `/spans/traces/${trace.traceId}?at=${encodeURIComponent(trace.at)}&${scope}`;
const outline = await until(async () => {
  const body = await api(traceApi(web));
  return body.spans?.length === count(checkout) ? body : null;
}, "the checkout trace to be stored");
await until(async () => {
  const body = await api(traceApi(ai));
  return body.spans?.length === count(agent);
}, "the agent trace to be stored");

// The whole trace leaves the attributes out, yet carries what a row label needs.
const outlineRoot = outline.spans.find((span) => span.name === `POST ${route}`);
assert.equal(outlineRoot.httpStatus, "200");
assert.equal(outlineRoot.attributes, undefined);

const prefs = async () => (await api("/me/preferences")).spanViewer;
const setPrefs = (config) => api("/me/preferences/span-viewer", config, "PUT");
await setPrefs(DEFAULTS);
assert.deepEqual(await prefs(), DEFAULTS);
const refused = await fetch(`${apiBase}/me/preferences/span-viewer`, {
  method: "PUT",
  headers: {
    Authorization: `Bearer ${token}`,
    "Content-Type": "application/json",
  },
  body: JSON.stringify({ ...DEFAULTS, layout: "lanes" }),
});
assert.equal(refused.status, 422);
assert.deepEqual(await prefs(), DEFAULTS);

const browser = await chromium.launch({
  headless: true,
  executablePath: process.env.CHROMIUM_PATH || undefined,
  args: ["--disable-gpu"],
});
const problems = [];
async function session(options) {
  const context = await browser.newContext({ timezoneId: "UTC", ...options });
  const page = await context.newPage();
  page.on("pageerror", (error) => problems.push(error.message));
  page.on("console", (message) => {
    if (message.type() === "error") problems.push(message.text());
  });
  await page.goto(`${dashboard}/login`);
  await page.fill('input[type="email"]', "admin@localhost.com");
  await page.fill('input[type="password"]', "admin");
  await page.click('button[type="submit"]');
  await page.waitForURL((url) => !url.pathname.startsWith("/login"));
  return { context, page };
}
const traceUrl = (trace, spanId) =>
  `${dashboard}/spans/${trace.traceId}?at=${encodeURIComponent(trace.at)}&${scope}${spanId ? `&span=${spanId}` : ""}`;
const shot = async (page, name) => {
  await page.waitForTimeout(400);
  await page.screenshot({ path: resolve(output, name), fullPage: true });
  console.log("Screenshot", name);
};
const spans = (page) => page.locator("[data-span-key]");
const row = (page, name) =>
  page.locator("[data-span-key]", { hasText: name }).first();
const noSidewaysScroll = async (page, label) => {
  const extra = await page.evaluate(
    () => document.documentElement.scrollWidth - window.innerWidth,
  );
  assert(extra <= 0, `${label}: the page scrolls sideways by ${extra}px`);
};
async function openTrace(page, trace, spanId) {
  await page.goto(traceUrl(trace, spanId));
  await spans(page).first().waitFor();
}
async function applySettings(page, change) {
  await page.getByRole("button", { name: "View settings" }).click();
  const apply = page.getByRole("button", { name: "Apply" });
  await apply.waitFor();
  await change();
  const [response] = await Promise.all([
    page.waitForResponse(
      (r) =>
        r.url().includes("/me/preferences/span-viewer") &&
        r.request().method() === "PUT",
    ),
    apply.click(),
  ]);
  assert.equal(response.status(), 200);
  await apply.waitFor({ state: "hidden" });
}
const toggle = (page, name) => page.getByRole("switch", { name });
// A legend entry is the type's name followed by how many spans have it.
const legend = (page, type) =>
  page.getByText(new RegExp(`^\\s*${type}\\s*\\d+\\s*$`)).first();
const total = count(checkout);

// Desktop: the tree, the details beside it, folding, every setting, and the settings following the user.
const { page: desk } = await session({
  viewport: { width: 1440, height: 1000 },
});
await openTrace(desk, web);
assert.equal(await spans(desk).count(), total);
for (const service of [
  "api-gateway",
  "orders-service",
  "payments-service",
  "worker-service",
]) {
  await desk.getByText(service, { exact: true }).first().waitFor();
}
for (const type of ["Request", "HTTP call", "Database", "Cache", "Queue"]) {
  await legend(desk, type).waitFor();
}
await row(desk, `POST ${route}`).getByText("200", { exact: true }).waitFor();
await row(desk, "POST /v1/charges").getByText("502", { exact: true }).waitFor();
assert.equal(await desk.getByText("Error:").count(), 3);
await noSidewaysScroll(desk, "desktop tree");
await shot(desk, "desktop-tree.png");

const details = desk.getByRole("complementary", {
  name: "Span details",
});
assert.equal(await details.count(), 0);
const attributeRequests = [];
desk.on("request", (request) => {
  if (request.url().includes("/attributes"))
    attributeRequests.push(request.url());
});
await row(desk, "cart.load").getByRole("button", { name: "cart.load" }).click();
await details.getByText("cart.items").waitFor();
await details.getByText("App code").waitFor();
await details.getByText("2 children").waitFor();
await details.getByText("api-gateway").waitFor();
const chartBox = await desk.locator("[data-span-key]").first().boundingBox();
const detailsBox = await details.boundingBox();
assert(
  detailsBox.x >= chartBox.x + chartBox.width - 1,
  "the details sit beside the chart, not over it",
);
await shot(desk, "desktop-details.png");
await details.getByRole("button", { name: /GET cart:u_5521/ }).click();
await details.getByText("Cache").waitFor();
await details.getByText("db.system.name").waitFor();
await details
  .getByRole("button", { name: "Open the parent span, cart.load" })
  .click();
await details.getByText("2 children").waitFor();
assert.equal(
  attributeRequests.length,
  2,
  "a span's attributes are fetched once, when it is first opened",
);
await desk.keyboard.press("Escape");
await details.waitFor({ state: "hidden" });

await desk.getByRole("button", { name: "Collapse all" }).click();
assert.equal(await spans(desk).count(), 1);
await desk
  .getByRole("button", { name: `Show ${total - 1} hidden spans` })
  .waitFor();
await desk.getByLabel("Error in the hidden spans").waitFor();
await desk.getByRole("button", { name: "Expand all" }).click();
assert.equal(await spans(desk).count(), total);
await row(desk, "cart.load")
  .getByRole("button", { name: "Collapse children" })
  .click();
assert.equal(await spans(desk).count(), total - 2);
await row(desk, "cart.load")
  .getByRole("button", { name: "Show 2 hidden spans" })
  .click();
assert.equal(await spans(desk).count(), total);

await desk.getByRole("button", { name: "View settings" }).click();
assert(await desk.getByRole("button", { name: "Apply" }).isDisabled());
await toggle(desk, "Self time").waitFor();
await toggle(desk, "Parent box").waitFor();
await desk.getByRole("button", { name: "Flame" }).click();
assert.equal(await toggle(desk, "Self time").count(), 0);
assert.equal(await toggle(desk, "Parent box").count(), 0);
await toggle(desk, "Time breakdown").waitFor();
await shot(desk, "desktop-settings-flame.png");
await desk.keyboard.press("Escape");
// Closing the menu without Apply changes nothing.
assert.equal(await desk.locator(".wf-row").count(), total);
assert.deepEqual(await prefs(), DEFAULTS);

await applySettings(desk, async () => {
  await desk.getByRole("button", { name: "Flame" }).click();
  await toggle(desk, "Time breakdown").click();
});
await desk.getByText("Where the time went").waitFor();
assert.equal(await desk.locator("button.wf-block").count(), total);
assert.equal(await desk.locator(".wf-row").count(), 0);
assert.equal(
  await desk.getByRole("button", { name: "Collapse all" }).count(),
  0,
);
assert.deepEqual(await prefs(), {
  ...DEFAULTS,
  layout: "flame",
  breakdown: true,
});
await desk.locator("button.wf-block", { hasText: "cart.load" }).click();
await details.getByText("cart.items").waitFor();
await shot(desk, "desktop-flame.png");

// Another browser of the same user starts with nothing stored locally and gets the same view from the server.
const { page: other, context: otherContext } = await session({
  viewport: { width: 1440, height: 1000 },
});
await openTrace(other, web);
await other.getByText("Where the time went").waitFor();
assert.equal(await other.locator("button.wf-block").count(), total);
await otherContext.close();

await applySettings(desk, async () => {
  await desk.getByRole("button", { name: "Tree" }).click();
  await toggle(desk, "Self time").click();
  await toggle(desk, "Parent box").click();
});
assert.deepEqual(await prefs(), {
  layout: "tree",
  selfTime: true,
  breakdown: true,
  parentBox: true,
});
assert.equal(await desk.locator(".wf-row").count(), total);
await desk
  .getByText(/· \d+ms self/)
  .first()
  .waitFor();
// One box per span that contains others.
assert.equal(await desk.locator(".wf-track > .rounded-\\[3px\\]").count(), 9);
await shot(desk, "desktop-every-option.png");
await desk.reload();
await spans(desk).first().waitFor();
await desk.getByText("Where the time went").waitFor();
assert.equal(await desk.locator(".wf-track > .rounded-\\[3px\\]").count(), 9);

// A link to one span unfolds, marks and opens it.
const chargesInsert = [...web.ids].find(([node]) =>
  node.name.startsWith("INSERT INTO charges"),
)[1];
await openTrace(desk, web, chargesInsert);
const marked = desk.locator('[aria-current="true"]');
await marked.waitFor();
assert.match(await marked.textContent(), /INSERT INTO charges/);
await details.getByText("db.query.text").waitFor();
await details.getByText("Error", { exact: true }).waitFor();

// The endpoint page shows the spans below its own span, on a timeline of the whole request.
await setPrefs(DEFAULTS);
await desk.goto(
  `${dashboard}/endpoints/${encodeURIComponent(`POST ${route}`)}?${scope}&preset=1h`,
);
await desk.locator("tbody tr").first().click();
await spans(desk).first().waitFor();
assert.equal(await spans(desk).count(), total - 1);
assert.equal(await row(desk, "response.encode").count(), 1);
await row(desk, "POST /internal/orders")
  .getByText("200", { exact: true })
  .waitFor();
await shot(desk, "desktop-endpoint.png");
await desk.getByRole("link", { name: "Open the whole trace" }).click();
await desk.waitForURL((url) => url.pathname === `/spans/${web.traceId}`);
await spans(desk).first().waitFor();
assert.equal(await spans(desk).count(), total);

await openTrace(desk, ai);
assert.equal(await spans(desk).count(), count(agent));
for (const type of [
  "Agent",
  "Model",
  "Tool",
  "Embeddings",
  "Guardrail",
  "HTTP call",
]) {
  await legend(desk, type).waitFor();
}
// The icon says what the span is, so the operation prefix is left off the label.
await row(desk, "lookup_order").waitFor();
assert.equal(await desk.getByText("execute_tool lookup_order").count(), 0);
await shot(desk, "desktop-agent.png");

// Phone: two-line rows that fit the screen, details in a sheet from the bottom, the same settings.
const { page: phone } = await session({ ...devices["Pixel 7"] });
const screen = phone.viewportSize();
await openTrace(phone, web);
assert.equal(await spans(phone).count(), total);
await noSidewaysScroll(phone, "phone tree");
const first = await spans(phone).first().boundingBox();
assert.equal(first.height, 42, "a row on a phone is two lines");
assert(first.x >= 0 && first.x + first.width <= screen.width);
const lastBar = await row(phone, "response.encode").boundingBox();
assert(lastBar.x + lastBar.width <= screen.width);
await shot(phone, "phone-tree.png");

const sheet = phone.getByRole("dialog");
assert.equal(await sheet.count(), 0);
await row(phone, "cart.load").scrollIntoViewIfNeeded();
await row(phone, "cart.load").getByRole("button", { name: "cart.load" }).tap();
await sheet.getByText("cart.items").waitFor();
await phone.waitForTimeout(600);
const sheetBox = await sheet.boundingBox();
assert.equal(Math.round(sheetBox.width), screen.width);
assert(
  Math.abs(sheetBox.y + sheetBox.height - screen.height) <= 1,
  "the sheet rises from the bottom edge",
);
assert(sheetBox.height <= screen.height * 0.86);
await phone.screenshot({ path: resolve(output, "phone-details.png") });
await sheet.getByRole("button", { name: /GET cart:u_5521/ }).tap();
await sheet.getByText("db.system.name").waitFor();
await sheet.getByRole("button", { name: "Close" }).tap();
await sheet.waitFor({ state: "hidden" });

await phone.getByRole("button", { name: "View settings" }).tap();
const menu = phone
  .getByRole("button", { name: "Apply" })
  .locator("xpath=../..");
await menu.waitFor();
const menuBox = await menu.boundingBox();
assert(
  menuBox.x >= 0 && menuBox.x + menuBox.width <= screen.width,
  "the settings menu fits the phone",
);
await phone.screenshot({ path: resolve(output, "phone-settings.png") });
await phone.keyboard.press("Escape");

await applySettings(phone, async () => {
  await toggle(phone, "Self time").tap();
  await toggle(phone, "Time breakdown").tap();
  await toggle(phone, "Parent box").tap();
});
await phone.getByText("Where the time went").waitFor();
assert.equal(await phone.locator(".wf-track > .rounded-\\[3px\\]").count(), 9);
await noSidewaysScroll(phone, "phone tree with every option");
await shot(phone, "phone-every-option.png");

await applySettings(phone, async () => {
  await phone.getByRole("button", { name: "Flame" }).tap();
});
assert.equal(await phone.locator("button.wf-block").count(), total);
await noSidewaysScroll(phone, "phone flame");
await phone.locator("button.wf-block").first().tap();
await sheet.getByText("http.route").waitFor();
await phone.waitForTimeout(600);
await phone.screenshot({ path: resolve(output, "phone-flame-details.png") });
await sheet.getByRole("button", { name: "Close" }).tap();
await sheet.waitFor({ state: "hidden" });
await shot(phone, "phone-flame.png");

// On a phone a linked span is marked, but its details wait for a tap: a sheet would cover the trace.
await setPrefs(DEFAULTS);
await openTrace(phone, web, chargesInsert);
await phone.locator('[aria-current="true"]').waitFor();
assert.equal(await sheet.count(), 0);

await openTrace(phone, ai);
assert.equal(await spans(phone).count(), count(agent));
await noSidewaysScroll(phone, "phone agent trace");
await shot(phone, "phone-agent.png");

// Between the two the chart keeps its width and the details slide in from the side.
const { page: tablet } = await session({
  viewport: { width: 900, height: 1100 },
});
await openTrace(tablet, web);
await row(tablet, "cart.load")
  .getByRole("button", { name: "cart.load" })
  .click();
const side = tablet.getByRole("dialog");
await side.getByText("cart.items").waitFor();
await tablet.waitForTimeout(600);
await tablet.screenshot({ path: resolve(output, "tablet-details.png") });
const sideBox = await side.boundingBox();
assert(
  sideBox.x > 400 && Math.round(sideBox.x + sideBox.width) === 900,
  "the details slide in from the right edge",
);
assert.equal(Math.round(sideBox.height), 1100);
await noSidewaysScroll(tablet, "tablet");

await setPrefs(DEFAULTS);
await browser.close();
assert.deepEqual(problems, [], "the dashboard logged errors");
console.log("Span viewer E2E passed");
