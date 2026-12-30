// Run against the website export served by wrangler dev with node testing/website/seo.mjs
import assert from "node:assert/strict";

const { chromium } = await import(
  process.env.PLAYWRIGHT_MODULE ?? "../shop/traffic/node_modules/playwright/index.mjs"
);
const origin = new URL(process.argv[2] ?? "http://localhost:8787").origin;
const browser = await chromium.launch({ executablePath: process.env.CHROMIUM_PATH });

try {
  const crawler = await browser.newPage({ javaScriptEnabled: false });
  await crawler.route("**/*", (route) =>
    route.request().resourceType() === "document" ? route.continue() : route.abort(),
  );
  const sitemap = await crawler.request.get(origin + "/sitemap.xml");
  assert.ok(sitemap.ok());
  const paths = Array.from((await sitemap.text()).matchAll(/<loc>(.*?)<\/loc>/g), (match) =>
    new URL(match[1]).pathname,
  );
  assert.equal(new Set(paths).size, paths.length);
  for (const path of ["/self-hosted", "/product/session-replay", "/product/rum", "/blog", "/releases"]) {
    assert.ok(paths.includes(path), path);
  }
  assert.ok(!paths.some((path) => path.startsWith("/releases/")));
  for (const path of ["/pricing", "/pricing/"]) {
    const response = await crawler.request.get(origin + path, { maxRedirects: 0 });
    assert.equal(response.status(), 301, path);
    assert.equal(new URL(response.headers().location, origin).href, origin + "/cloud");
  }

  const articles = new Map();
  let answers = 0;
  for (const path of paths) {
    const response = await crawler.goto(origin + path);
    assert.equal(response.status(), 200, path);
    assert.equal(response.url(), origin + path);
    const { schemas, visible } = await crawler.evaluate(() => {
      const clean = (text) => text.replace(/\s+/g, " ").trim();
      const schemas = Array.from(document.querySelectorAll('script[type="application/ld+json"]'))
        .flatMap((script) => {
          const data = JSON.parse(script.textContent);
          return data["@graph"] ?? data;
        });
      const visible = Array.from(document.querySelectorAll("details.faq-q"), (row) => {
        row.open = true;
        return [clean(row.querySelector("summary span").innerText), clean(row.querySelector(".faq-a").innerText)];
      });
      return { schemas, visible };
    });
    const faq = schemas.filter((item) => item["@type"] === "FAQPage");
    if (visible.length || faq.length) {
      assert.equal(faq.length, 1, path);
      assert.deepEqual(faq[0].mainEntity.map((q) => [q.name, q.acceptedAnswer.text]), visible, path);
      answers += visible.length;
    }
    if (path === "/self-hosted" || path === "/product/session-replay") {
      assert.ok(visible.length > 0, path);
    }
    if (!path.startsWith("/blog/")) continue;
    const canonical = "https://tracewayapp.com" + path;
    const article = schemas.find((item) => item["@type"] === "BlogPosting");
    const crumbs = schemas.find((item) => item["@type"] === "BreadcrumbList");
    assert.equal(await crawler.locator('link[rel="canonical"]').getAttribute("href"), canonical);
    assert.equal(article.url, canonical);
    assert.equal(crumbs.itemListElement.at(-1).item, canonical);
    articles.set(path, article.articleSection);
  }
  assert.ok(articles.size > 0);
  console.log(`Checked ${paths.length} sitemap URLs, ${articles.size} articles and ${answers} FAQ answers.`);

  const page = await browser.newPage({ viewport: { width: 390, height: 844 } });
  await page.context().addCookies([{ name: "tw_consent", value: "v1:analytics=0", url: origin }]);
  await page.route("**/*", (route) =>
    new URL(route.request().url()).origin === origin ? route.continue() : route.abort(),
  );
  await page.addInitScript(() => {
    Object.defineProperty(navigator, "clipboard", {
      value: {
        async writeText(text) {
          window.copied = text;
        },
      },
    });
  });
  await page.goto(origin + "/blog", { waitUntil: "networkidle" });
  const tabs = page.getByRole("tab");
  const panel = page.getByRole("tabpanel");
  const last = (await tabs.count()) - 1;
  assert.ok(last > 0);
  await tabs.first().focus();
  for (const [key, index] of [["ArrowLeft", last], ["ArrowRight", 0], ["End", last], ["Home", 0]]) {
    await page.keyboard.press(key);
    const tab = tabs.nth(index);
    assert.ok(await tab.evaluate((el) => el === document.activeElement));
    assert.equal(await tab.getAttribute("aria-selected"), "true");
    assert.equal(await tab.getAttribute("aria-controls"), await panel.getAttribute("id"));
    assert.equal(await panel.getAttribute("aria-labelledby"), await tab.getAttribute("id"));
    assert.equal(await page.locator('[role="tab"][tabindex="0"]').count(), 1);
  }
  for (let index = last; index >= 0; index--) {
    const tab = tabs.nth(index);
    await tab.click();
    const topic = await tab.locator("span").first().innerText();
    const expected = [...articles.keys()].filter((path) => !index || articles.get(path) === topic);
    const links = await panel.getByRole("link").evaluateAll((cards) => cards.map((card) => card.pathname));
    assert.deepEqual(links.sort(), expected.sort(), topic);
  }
  await page.getByRole("button", { name: "Open menu" }).click();
  await page.getByRole("dialog").getByRole("link", { name: "Self-hosted" }).click();
  await page.waitForURL(origin + "/self-hosted");
  await page.getByRole("button", { name: "Copy Docker command" }).waitFor();
  const snippets = await page.locator("main pre code").allTextContents();
  assert.match(snippets[0], /^docker run /);
  assert.doesNotMatch(snippets[0], /DUCKDB_MEMORY_LIMIT/);
  for (const setting of ["PROTOCOL", "ENDPOINT", "HEADERS"]) {
    assert.ok(snippets[1].includes("OTEL_EXPORTER_OTLP_" + setting + "="), setting);
  }
  assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  for (const [index, name] of ["Copy Docker command", "Copy all three settings"].entries()) {
    const button = page.getByRole("button", { name });
    const box = await button.boundingBox();
    assert.ok(box.x >= 0 && box.x + box.width <= page.viewportSize().width, name);
    await button.click();
    assert.equal(await page.evaluate(() => window.copied), snippets[index], name);
  }
  await page.setViewportSize({ width: 1024, height: 768 });
  for (const block of await page.locator("main pre").all()) {
    assert.ok(await block.evaluate((el) => el.scrollWidth <= el.clientWidth), "desktop code fits");
  }
  console.log("Blog filters, keyboard controls, mobile navigation and copy buttons passed.");
} finally {
  await browser.close();
}
