import assert from "node:assert/strict";

const { chromium } = await import(
  process.env.PLAYWRIGHT_MODULE ??
    "../shop/traffic/node_modules/playwright/index.mjs"
);
const origin = process.env.DASHBOARD_URL ?? "http://localhost:5173";

const start = Date.UTC(2026, 0, 1);
const sessionId = "00000000-0000-4000-8000-000000000001";
const project = {
  id: "00000000-0000-4000-8000-000000000002",
  name: "Flutter fixture",
  framework: "flutter",
  organizationId: 1,
  role: "user",
};
const event = (ms, type, data) => ({ timestamp: start + ms, type, data });
const element = (id, tagName, childNodes, attributes = {}) => ({
  id,
  type: 2,
  tagName,
  attributes,
  childNodes,
});

// Flutter emits a Meta and FullSnapshot at the same timestamp, both at clip start and on backgrounding.
function snapshot(ms, label, away = false) {
  const id = away ? 9 : 16;
  const screen = element(
    8,
    "div",
    [element(id, "div", [{ type: 3, id: id + 1, textContent: label }])],
    {
      id: "tw",
      style:
        "padding:24px;color:white;background:#1e1e1e;height:100vh;font:22px sans-serif",
    },
  );
  return [
    event(ms, 4, { href: "/", width: 390, height: 700 }),
    event(ms, 2, {
      initialOffset: { left: 0, top: 0 },
      node: {
        type: 0,
        id: 1,
        childNodes: [
          { type: 1, id: 2, name: "html", publicId: "", systemId: "" },
          element(3, "html", [
            element(4, "head", []),
            element(7, "body", [screen]),
          ]),
        ],
      },
    }),
  ];
}

const browser = await chromium.launch({
  executablePath: process.env.CHROMIUM_PATH,
});
try {
  const finalLabel = "App in the background";
  const events = [
    ...snapshot(0, "Home"),
    event(700, 3, {
      source: 0,
      texts: [{ id: 17, value: "Home updated" }],
      adds: [],
      removes: [],
      attributes: [],
    }),
    ...snapshot(3200, "Second capture"),
    ...snapshot(5000, finalLabel, true),
    event(6000, 5, { tag: "traceway.end", payload: {} }),
  ];
  const page = await browser.newPage({
    viewport: { width: 1280, height: 1000 },
  });
  await page.addInitScript((project) => {
    localStorage.setItem("AUTH_TOKEN", "local-fixture");
    localStorage.setItem("CURRENT_PROJECT_ID", project.id);
    localStorage.setItem("PROJECTS_CACHE_V2", JSON.stringify([project]));
    localStorage.setItem(
      "USER_ORGANIZATIONS",
      JSON.stringify([
        { id: 1, name: "Fixture", role: "user", timezone: "UTC" },
      ]),
    );
  }, project);
  await page.route("**/api/**", (route) => {
    const path = new URL(route.request().url()).pathname;
    let json = {};
    if (path === "/api/projects") json = [project];
    if (path.endsWith("/recording")) json = { events };
    if (path.endsWith(sessionId))
      json = {
        session: {
          id: sessionId,
          startedAt: new Date(start).toISOString(),
          endedAt: new Date(start + 6000).toISOString(),
          duration: 6000000000,
          hasRecording: true,
        },
        exceptions: [],
      };
    return route.fulfill({ json });
  });

  await page.goto(new URL("/sessions/" + sessionId, origin).href);
  const player = page.locator(".rr-player");
  const screen = player.frameLocator("iframe").locator("#tw");
  const clock = player.locator(".rr-timeline__time").first();
  await screen.getByText("Home", { exact: true }).waitFor();
  assert.equal(await clock.innerText(), "00:00");

  const toggle = player.locator(".rr-controller__btns button").first();
  // rrweb displays the final timestamp before the controller switches back to Play.
  const playIcon = await toggle.innerHTML();
  for (let play = 0; play < 2; play++) {
    await toggle.click();
    await screen
      .getByText("Home updated", { exact: true })
      .waitFor({ timeout: 3500 });
    await screen.getByText("Second capture", { exact: true }).waitFor();
    await screen.getByText(finalLabel, { exact: true }).waitFor();
    await page.waitForFunction(
      (icon) =>
        document.querySelector(".rr-controller__btns button")?.innerHTML ===
        icon,
      playIcon,
    );
  }
  console.log(
    "Flutter wireframe opened at the first frame and rendered the early mutation on both plays.",
  );
} finally {
  await browser.close();
}
