import assert from "node:assert/strict";
import { randomBytes } from "node:crypto";
import { mkdir } from "node:fs/promises";
import { resolve } from "node:path";

const playwright = await import(
  process.env.PLAYWRIGHT_MODULE ??
    "../shop/traffic/node_modules/playwright/index.mjs"
);
const engines = playwright.chromium ? playwright : playwright.default;
const { devices } = engines;

const output = resolve(process.argv[2] ?? "../filter-bar");
await mkdir(output, { recursive: true });
const env = (name, fallback) => process.env[`FILTER_BAR_${name}`] ?? fallback;
const backend = env("BACKEND", "http://localhost:8082");
const dashboard = env("DASHBOARD", "http://localhost:5180");
const email = env("EMAIL", "admin@localhost.com");
const password = env("PASSWORD", "admin");
const projectName = env("PROJECT", "Backend API");
const projectToken = env("TOKEN", "backend-dev-token");

const auth = await fetch(`${backend}/api/login`, {
  method: "POST",
  headers: { "Content-Type": "application/json" },
  body: JSON.stringify({ email, password }),
});
assert(auth.ok, "login failed");
const { projects, organizations, token } = await auth.json();
const project = projects.find((p) => p.name === projectName);
assert(project, `the ${projectName} project is missing`);
const organizationId = organizations[0].id;

// Three services with ten log lines and ten requests each, all named after the run.
const run = randomBytes(3).toString("hex");
const services = ["api", "payments", "search"].map((name) => `${name}-${run}`);
const [api, payments, search] = services;
const cities = ["Belgrade", "Berlin", "Kazan"];
const hex = (bytes) => randomBytes(bytes).toString("hex");
const nanos = (ms) => String(BigInt(Math.round(ms)) * 1_000_000n);
const attributes = (values) =>
  Object.entries(values).map(([key, value]) => ({
    key,
    value: { stringValue: value },
  }));
const send = async (signal, body) => {
  const response = await fetch(`${backend}/api/otel/v1/${signal}`, {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      Authorization: `Bearer ${projectToken}`,
    },
    body: JSON.stringify(body),
  });
  assert(response.ok, `${signal}: ${response.status}`);
};
const now = Date.now();
for (const service of services) {
  const resource = { attributes: attributes({ "service.name": service }) };
  const items = Array.from({ length: 10 }, (_, i) => ({
    at: now - i * 20_000,
    city: cities[i % 3],
  }));
  await send("logs", {
    resourceLogs: [
      {
        resource,
        scopeLogs: [
          {
            logRecords: items.map(({ at, city }) => ({
              timeUnixNano: nanos(at),
              severityNumber: 9,
              body: { stringValue: `request ${run} handled` },
              attributes: attributes({ city }),
            })),
          },
        ],
      },
    ],
  });
  await send("traces", {
    resourceSpans: [
      {
        resource,
        scopeSpans: [
          {
            spans: items.map(({ at, city }, i) => ({
              traceId: hex(16),
              spanId: hex(8),
              name: `GET /${i % 2 ? "a" : "b"}-${run}`,
              kind: 2,
              startTimeUnixNano: nanos(at),
              endTimeUnixNano: nanos(at + 50),
              attributes: attributes({
                "http.request.method": "GET",
                "http.route": `/${i % 2 ? "a" : "b"}-${run}`,
                city,
              }),
            })),
          },
        ],
      },
    ],
  });
}

const created = await fetch(
  `${backend}/api/synthetics/checks?projectId=${project.id}`,
  {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      Authorization: `Bearer ${token}`,
    },
    body: JSON.stringify({
      name: `monitor-${run}`,
      checkType: "http",
      config: { url: `${backend}/api/has-organizations`, method: "GET" },
      intervalSeconds: 300,
      timeoutSeconds: 5,
      failureThreshold: 2,
      enabled: false,
    }),
  },
);
assert(created.ok, `monitor: ${created.status}`);
const monitor = await created.json();

const projectPages = [
  "/issues",
  "/endpoints",
  "/tasks",
  "/spans",
  "/logs",
  "/dashboards",
  "/slos",
  "/monitors",
  "/monitors/post-mortems",
  "/on-call",
  "/notifications/history",
  "/profiles",
  "/ai-traces",
  "/ai-traces/conversations",
  "/ai-traces/users",
  `/monitors/${monitor.id}`,
];
const organizationPages = [
  "",
  "/issues",
  "/traces",
  "/logs",
  "/dashboards",
  "/monitors",
  "/on-call",
].map((path) => `/organization${path}`);

const browser = await engines[env("BROWSER", "chromium")].launch({
  executablePath: process.env.CHROMIUM_PATH || undefined,
});

async function check(name, options) {
  const phone = !!options.isMobile;
  const context = await browser.newContext(options);
  const page = await context.newPage();
  page.setDefaultTimeout(10_000);
  const errors = [];
  page.on("pageerror", (error) => errors.push(error.message));
  page.on("console", (message) => {
    if (message.type() === "error") errors.push(message.text());
  });
  let shot = 0;
  const screenshot = async (label) => {
    // Menus and dialogs fade in.
    await page.waitForTimeout(250);
    await page.screenshot({
      path: `${output}/${name}-${String(++shot).padStart(2, "0")}-${label}.png`,
    });
  };
  const input = () =>
    page.locator("[role=combobox][aria-autocomplete=list]").first();
  const settle = async () => {
    await page.waitForLoadState("networkidle").catch(() => {});
    await page.waitForTimeout(200);
  };
  const chips = async () =>
    (await page.locator("[data-filter-pill]").allInnerTexts()).map((text) =>
      text.replace(/\s+/g, " "),
    );
  const expectChips = async (expected, message) => {
    for (let i = 0; i < 40; i++) {
      if ((await chips()).join("|") === expected.join("|")) return;
      await page.waitForTimeout(100);
    }
    assert.deepEqual(await chips(), expected, `${name}: ${message}`);
  };
  const url = (path, query = {}) =>
    `${dashboard}${path}?${new URLSearchParams(path.startsWith("/organization") ? { organizationId, ...query } : { projectId: project.id, ...query })}`;
  const open = async (path, query) => {
    await page.goto(url(path, query));
    await settle();
  };
  const type = async (text) => {
    await input().click();
    await input().pressSequentially(text);
  };
  const suggestions = () =>
    page.getByRole("listbox").getByRole("option").allInnerTexts();
  const option = (text) =>
    page.getByRole("option", { name: text, exact: false }).first();
  const clear = async () => {
    await page
      .getByRole("button", { name: "Clear", exact: true })
      .first()
      .click();
    await expectChips([], "Clear left a filter");
    await settle();
  };

  await page.goto(`${dashboard}/login`);
  await settle();
  await page.fill("input[type=email]", email);
  await page.fill("input[type=password]", password);
  await page.keyboard.press("Enter");
  await page.waitForURL((u) => !u.pathname.startsWith("/login"));

  await open("/logs", { preset: "60m" });
  await type(run);
  await input().press("Enter");
  await expectChips([`Message contains ${run}`], "the text search");
  await type("service!=pay");
  await option(payments).waitFor();
  await screenshot("logs-exclude-service");
  await option(payments).click();
  await expectChips(
    [`Message contains ${run}`, `Service is not ${payments}`],
    "an excluded service",
  );
  await settle();
  assert.equal(new URL(page.url()).searchParams.get("serviceOp"), "!=");
  assert.equal(await page.getByText(payments, { exact: true }).count(), 1);

  await type("log.city=");
  await option("Kazan").waitFor();
  assert.equal((await suggestions()).length, 3, "one suggestion per city");
  await screenshot("logs-attribute-values");
  await option("Kazan").click();
  const city = "log.city is Kazan";
  await expectChips(
    [`Message contains ${run}`, `Service is not ${payments}`, city],
    "an attribute",
  );
  await settle();
  await screenshot("logs-filtered");

  await page.getByRole("button", { name: "More options" }).click();
  await page.getByRole("button", { name: "Edit as text" }).click();
  const text = page.getByRole("textbox", { name: "Edit as text" });
  assert.equal(
    await text.inputValue(),
    `text:${run} serviceName!=${payments} @log.city=Kazan`,
  );
  assert(
    await text.evaluate((el) => el.scrollWidth <= el.clientWidth + 1),
    `${name}: the text query is cut off`,
  );
  await screenshot("logs-as-text");
  await text.fill(`text:${run} serviceName:${api} @log.city!=Kazan`);
  await text.press("Enter");
  await expectChips(
    [`Message contains ${run}`, `Service is ${api}`, "log.city is not Kazan"],
    "a query typed as text",
  );
  await settle();

  await page
    .getByRole("button", { name: `Change value, ${api}`, exact: true })
    .click();
  await option(search).waitFor();
  await screenshot("logs-change-value");
  await input().fill("sea");
  await input().press("Enter");
  const city2 = "log.city is not Kazan";
  await expectChips(
    [`Message contains ${run}`, `Service is ${search}`, city2],
    "Enter takes the best match and leaves the other filters alone",
  );
  await settle();

  await type(`service is ${api}`);
  await input().press("Enter");
  await expectChips(
    [
      `Message contains ${run}`,
      `Service is ${search}`,
      city2,
      `Service is ${api}`,
    ],
    "a second filter on one field",
  );
  await page.getByText("at the same time, so nothing matches").waitFor();
  await settle();
  await screenshot("logs-contradiction");
  assert.equal(
    new URL(page.url()).searchParams.get("field"),
    `serviceName=${api}`,
  );
  for (const service of [search, api]) {
    await page
      .getByTitle(`Service is ${service}`)
      .getByRole("button", { name: /^Change comparison/ })
      .click();
    await page.getByRole("option", { name: "is not" }).click();
    await page.getByTitle(`Service is not ${service}`).waitFor();
    await settle();
  }
  assert.equal(await page.getByText(search, { exact: true }).count(), 1);
  assert((await page.getByText(payments, { exact: true }).count()) > 0);
  await page.reload();
  await settle();
  const pills = [
    `Message contains ${run}`,
    `Service is not ${search}`,
    city2,
    `Service is not ${api}`,
  ];
  await expectChips(pills, "a link with two filters on one field");
  await screenshot("logs-two-services");

  await page.getByRole("button", { name: "Clear", exact: true }).click();
  await expectChips([], "Clear");
  await page.getByRole("button", { name: "Undo" }).click();
  await expectChips(pills, "Undo");
  await settle();

  const saved = `${name} ${run}`;
  await page.getByRole("button", { name: "Saved filters" }).click();
  await page.getByText("Save current filters").click();
  const dialog = page.getByRole("alertdialog");
  await dialog.getByRole("textbox").first().fill(saved);
  await screenshot("logs-save");
  await page.getByRole("button", { name: "New Saved Filter" }).click();
  await dialog.waitFor({ state: "detached" });
  await clear();
  await page.getByRole("button", { name: /Saved filters/ }).click();
  await page.getByText(saved).first().waitFor();
  await screenshot("logs-saved-list");
  await page.getByText(saved).first().click();
  await expectChips(pills, "a saved filter");
  await settle();

  await open("/account");
  await open("/logs");
  await expectChips(pills, "remembered filters");
  await page.goBack();
  await settle();
  assert.equal(
    new URL(page.url()).pathname,
    "/account",
    `${name}: Back stops at the restored page first`,
  );
  await open("/logs");
  await clear();
  await open("/logs");
  await expectChips([], "Clear forgets the filters");

  const endpoint = (letter) =>
    `/endpoints/${encodeURIComponent(`GET /${letter}-${run}`)}`;
  await open(endpoint("a"));
  await type("city=Kaz");
  await option("Kazan").click();
  await expectChips(["city is Kazan"], "an endpoint attribute");
  await settle();
  await open(endpoint("b"));
  await expectChips([], "filters of another endpoint");
  await open(endpoint("a"));
  await expectChips(["city is Kazan"], "each endpoint keeps its own filters");
  await settle();
  await screenshot("endpoint-remembered");
  await clear();

  await open("/organization/logs", { preset: "60m" });
  await type(`service~=${run}`);
  await input().press("Enter");
  await expectChips([`Service contains ${run}`], "organization logs operator");
  await settle();
  await type("log.city!=");
  await option("Berlin").waitFor();
  await screenshot("organization-logs-suggestions");
  await option("Berlin").click();
  await expectChips(
    [`Service contains ${run}`, "log.city is not Berlin"],
    "organization logs attribute",
  );
  await settle();
  await page.reload();
  await settle();
  await expectChips(
    [`Service contains ${run}`, "log.city is not Berlin"],
    "organization logs link",
  );
  await page.getByTestId("org-log-row").first().click();
  const link = await page
    .getByRole("link", { name: `Open in ${projectName}` })
    .getAttribute("href");
  const params = new URL(link, dashboard).searchParams;
  assert.equal(params.get("serviceOp"), "~=");
  assert.equal(params.get("attr"), "log.city!=Berlin");
  await clear();

  for (const path of [...projectPages, ...organizationPages]) {
    await open(path);
    await input().waitFor();
    const measured = await page.evaluate(() => {
      const box = document.querySelector(
        "[role=combobox][aria-autocomplete=list]",
      );
      const tools = [
        ...box.closest(".layout").querySelectorAll(".tools button"),
      ];
      return {
        overflow:
          document.documentElement.scrollWidth -
          document.documentElement.clientWidth,
        bar: box.closest(".bar").getBoundingClientRect().toJSON(),
        width: innerWidth,
        font: parseFloat(getComputedStyle(box).fontSize),
        tool: Math.min(
          ...tools.map((el) => {
            const rect = el.getBoundingClientRect();
            return Math.min(rect.width, rect.height);
          }),
        ),
      };
    });
    assert(measured.overflow <= 0, `${name} ${path} scrolls sideways`);
    assert(
      measured.bar.width >= 280 && measured.bar.right <= measured.width,
      `${name} ${path}: the bar does not fit (${measured.bar.width}px)`,
    );
    if (phone) {
      assert(measured.font >= 16, `${path}: iOS zooms into ${measured.font}px`);
      assert(measured.tool >= 44, `${path}: a ${measured.tool}px button`);
    }
    await input().click();
    await page.waitForTimeout(150);
    // A bar with only a text search has nothing to suggest until something is typed.
    const list = page.getByRole("listbox");
    const panel = (await list.count()) ? await list.boundingBox() : null;
    if (panel)
      assert(
        panel.x >= 0 &&
          panel.x + panel.width <= page.viewportSize().width + 0.5,
        `${name} ${path}: suggestions leave the screen`,
      );
    await screenshot(path.slice(1).replaceAll("/", "-"));
    await page.keyboard.press("Escape");
  }
  // WebKit logs this for every request the script cancels by opening the next page.
  const real = errors.filter((text) => !text.endsWith("Load failed"));
  assert.deepEqual(real, [], `${name}: console errors`);
  await context.close();
  console.log(`${name}: ok, ${shot} screenshots`);
}

const { defaultBrowserType: _, ...iphone } = devices["iPhone 14"];
const results = await Promise.allSettled([
  check("desktop", { viewport: { width: 1360, height: 860 } }),
  check("phone", iphone),
]);
await browser.close();
const failed = results.filter((result) => result.status === "rejected");
for (const { reason } of failed) console.error(reason);
process.exit(failed.length ? 1 : 0);
