// With the website served locally, run: node testing/website/flutter-replay-links.mjs http://localhost:3000
// Uses Playwright installed in testing/shop/traffic and follows links to the live docs.
import assert from "node:assert/strict";

const { chromium } = await import(
  process.env.PLAYWRIGHT_MODULE ?? "../shop/traffic/node_modules/playwright/index.mjs"
);
const url = new URL("/product/flutter-session-replay", process.argv[2] ?? "http://localhost:3000").href;
const docs = "https://docs.tracewayapp.com";
const quickStart = "Flutter Quick Start";
const capture = "Configure Session Capture";
const guides = [
  ["Set up Flutter replay", quickStart, "Installation"],
  ["Configure masks", capture, "Mark widgets with a mask"],
  ["Set up wireframe replay", capture, "Step 1: Turn on replay and set the limits in the app"],
  ["Install the video encoder", quickStart, "Video (Flutter only)"],
  ["Set up the browser SDK", "JS SDK Overview", "Via CDN"],
  ["Flutter quick start", quickStart],
  ["Self-host Traceway", "All-in-One Container", "Quick Start"],
];

async function checkLanding(page, title, section) {
  const h1 = page.getByRole("heading", { name: title, level: 1, exact: true });
  await h1.waitFor();
  if (!section) return;

  // Nextra places each fragment ID on an anchor inside the heading.
  await page.waitForFunction((text) => {
    const anchor = document.getElementById(decodeURIComponent(location.hash.slice(1)));
    const heading = anchor?.closest("h2, h3, h4");
    if (heading?.textContent.trim() !== text) return false;
    const rect = heading.getBoundingClientRect();
    return rect.bottom > 0 && rect.top < innerHeight;
  }, section);
}

const browser = await chromium.launch({ executablePath: process.env.CHROMIUM_PATH });
try {
  for (const width of [1440, 390]) {
    const context = await browser.newContext({ viewport: { width, height: 900 }, hasTouch: width < 500 });
    const page = await context.newPage();
    const response = await page.goto(url);
    assert.equal(response.status(), 200);
    const reject = page.getByRole("button", { name: "Reject all", exact: true });
    if (await reject.isVisible()) await reject.click();
    const main = page.getByRole("main");
    assert.equal(await main.getByRole("link").count(), guides.length + 2, "Cover every link in the page body");
    const activate = (link) => (width < 500 ? link.tap() : link.click());

    for (const [label, title, section] of guides) {
      const link = main.getByRole("link", { name: label, exact: true });
      const href = await link.getAttribute("href");
      assert.equal(new URL(href).origin, docs, label);
      const [guide] = await Promise.all([page.waitForEvent("popup"), activate(link)]);
      await guide.waitForURL(href);
      assert.equal(await guide.evaluate(() => window.opener), null, label);
      await checkLanding(guide, title, section);
      await guide.close();
      assert.equal(page.url(), url, label);
    }

    await activate(main.getByRole("link", { name: "Compare capture modes" }));
    await page.waitForURL(url + "#capture-modes");
    await page.waitForFunction(() => {
      const top = document.querySelector("#capture-modes h2").getBoundingClientRect().top;
      return top >= 0 && top < innerHeight / 2;
    });
    await activate(main.getByRole("link", { name: "Flutter 1.x video experiment" }));
    await page.waitForURL(new URL("/blog/flutter-session-replay", url).href);
    await checkLanding(page, "Flutter Session Replay: See What the User Did");
    await context.close();
    console.log(`All nine Flutter replay links passed at ${width}px`);
  }
} finally {
  await browser.close();
}
