// Run against the docs build served by wrangler dev, e.g. node testing/website/docs-navigation.mjs http://localhost:8787
import assert from "node:assert/strict";

const { chromium } = await import(
  process.env.PLAYWRIGHT_MODULE ?? "../shop/traffic/node_modules/playwright/index.mjs"
);
const origin = new URL(process.argv[2] ?? "http://localhost:8787").origin;
const browser = await chromium.launch({ executablePath: process.env.CHROMIUM_PATH });
try {
  const page = await browser.newPage({ javaScriptEnabled: false });
  const sitemap = await page.request.get(origin + "/sitemap-0.xml");
  assert.ok(sitemap.ok());
  const xml = await sitemap.text();
  for (const [source, target] of [
    ["/", "/client"],
    ["/learn/collector-symbolicator", "/symbolicator/opentelemetry"],
    ["/learn/symbolication-js", "/symbolicator/javascript"],
    ["/learn/symbolicator-library", "/symbolicator/library"],
  ]) {
    const response = await page.request.get(origin + source, { maxRedirects: 0 });
    assert.equal(response.status(), 301, source);
    assert.equal(new URL(response.headers().location, origin).pathname, target);
    assert.ok(!xml.includes(`<loc>https://docs.tracewayapp.com${source}</loc>`), source);
    assert.ok(xml.includes(`<loc>https://docs.tracewayapp.com${target}</loc>`), target);
  }
  assert.ok(!xml.includes("<loc>https://docs.tracewayapp.com</loc>"));

  await page.goto(origin + "/client");
  const cards = page.locator("a.framework-picker-card[href]");
  assert.equal(await cards.count(), 11);
  await cards.filter({ hasText: "Vue.js" }).click();
  assert.equal(page.url(), origin + "/client/vue");
  const sidebar = page.locator(".nextra-sidebar-container").first();
  assert.equal(await sidebar.locator(".sdk-selector-trigger").textContent(), "Vue.js");
  for (const text of await sidebar.locator('a[href^="/client/"]').allTextContents()) {
    assert.ok(text.trim(), "A sidebar link has no text in the exported HTML");
  }
  await sidebar.locator('a[href="/client/vue/composables"]').click();
  assert.equal(page.url(), origin + "/client/vue/composables");

  const hydrated = await browser.newPage();
  await hydrated.goto(origin + "/client/vue", { waitUntil: "networkidle" });
  await hydrated.goto(origin + "/client/js-sdk/initialization", { waitUntil: "networkidle" });
  const nav = hydrated.locator(".nextra-sidebar-container:visible").first();
  assert.equal(await nav.locator(".sdk-selector-trigger").textContent(), "Vue.js");
  assert.equal(await nav.locator('a[href="/client/react/hooks"]').isVisible(), false);
  await nav.locator(".sdk-selector-trigger").click();
  await nav.locator('.sdk-selector-option[href="/client/flutter"]').click();
  await hydrated.waitForURL(origin + "/client/flutter");
  await hydrated.getByRole("heading", { name: "Flutter Quick Start", level: 1 }).waitFor();
  await hydrated.locator('link[rel="canonical"][href="https://docs.tracewayapp.com/client/flutter"]')
    .waitFor({ state: "attached", timeout: 5000 });
  assert.equal(await hydrated.locator('link[rel="canonical"]').count(), 1);
  console.log("Docs redirects, sitemap, static navigation and SDK switching passed");
} finally {
  await browser.close();
}
