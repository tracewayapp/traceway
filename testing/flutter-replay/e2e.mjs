import { readFile } from "node:fs/promises";
import assert from "node:assert/strict";

const { chromium } = await import(
  process.env.PLAYWRIGHT_MODULE ??
    "../shop/traffic/node_modules/playwright/index.mjs"
);
const origin = process.env.DASHBOARD_URL ?? "http://localhost:5173";

const sessionId = "00000000-0000-4000-8000-000000000001";
const project = {
  id: "00000000-0000-4000-8000-000000000002",
  name: "Flutter fixture",
  framework: "flutter",
  organizationId: 1,
  role: "user",
};
// Recorded with traceway-flutter's WireframeCapture and assembleWireframeClip (2058952):
// a Text widget changes, the viewport rotates, then the app goes into the background.
const wireframeEvents = JSON.parse(
  await readFile(new URL("./wireframe.json", import.meta.url), "utf8"),
);
// A Chromium document recorded with rrweb.record, including two snapshot checkouts.
const browserEvents = JSON.parse(
  await readFile(new URL("./browser.json", import.meta.url), "utf8"),
);
const issueId = "00000000-0000-4000-8000-000000000003";
const issueHash = "0901010101010101";
const occurrence = {
  id: issueId,
  exceptionHash: issueHash,
  recordedAt: new Date(wireframeEvents.at(-1).timestamp).toISOString(),
  stackTrace: "FixtureError: wireframe",
  attributes: {},
};
const browser = await chromium.launch({
  executablePath: process.env.CHROMIUM_PATH,
});
let playIcon;
try {
  for (const [framework, issue] of [
    ["flutter", false],
    ["flutter", true],
    ["react", false],
  ]) {
    const isApp = framework === "flutter";
    const events = isApp ? wireframeEvents : browserEvents;
    const start = events[0].timestamp;
    const end = events.at(-1).timestamp;
    const finalLabel = isApp ? "App in the background" : "Final page";
    const page = await browser.newPage({
      viewport: { width: 1280, height: 1000 },
    });
    await page.addInitScript(
      (project) => {
        localStorage.setItem("AUTH_TOKEN", "local-fixture");
        localStorage.setItem("CURRENT_PROJECT_ID", project.id);
        localStorage.setItem("PROJECTS_CACHE_V2", JSON.stringify([project]));
        localStorage.setItem(
          "USER_ORGANIZATIONS",
          JSON.stringify([
            { id: 1, name: "Fixture", role: "user", timezone: "UTC" },
          ]),
        );
      },
      { ...project, framework },
    );
    // Make both rrweb initialization timers eligible in registration order.
    await page.addInitScript(() => {
      const schedule = window.setTimeout;
      window.setTimeout = (fn, delay, ...args) =>
        schedule(fn, Math.max(4, delay ?? 0), ...args);
    });
    await page.route("**/api/**", (route) => {
      const path = new URL(route.request().url()).pathname;
      let json = {};
      if (path === "/api/projects") json = [{ ...project, framework }];
      if (path.endsWith("/by-id/" + issueId))
        json = { exception: occurrence, sessionRecording: { events } };
      if (path.endsWith("/" + issueHash))
        json = { occurrences: [occurrence], pagination: { total: 1 } };
      if (path.endsWith("/recording")) json = { events };
      if (path.endsWith(sessionId))
        json = {
          session: {
            id: sessionId,
            startedAt: new Date(start).toISOString(),
            endedAt: new Date(end).toISOString(),
            duration: (end - start) * 1_000_000,
            hasRecording: true,
          },
          exceptions: [],
        };
      return route.fulfill({ json });
    });

    await page.goto(
      new URL(
        issue
          ? "/issues/" + issueHash + "/" + issueId
          : "/sessions/" + sessionId,
        origin,
      ).href,
    );
    const player = page.locator(".rr-player");
    const screen = player.frameLocator("iframe").locator("#tw");
    const clock = player.locator(".rr-timeline__time").first();
    const toggle = player.locator(".rr-controller__btns button").first();
    const waitForPlay = () =>
      page.waitForFunction(
        (icon) =>
          document.querySelector(".rr-controller__btns button")?.innerHTML ===
          icon,
        playIcon,
      );
    const endPreview = issue || !isApp;
    if (endPreview) {
      await screen.getByText(finalLabel, { exact: true }).waitFor();
      await waitForPlay();
      assert.equal(await clock.innerText(), "00:06");
      assert.equal(
        await player.locator("iframe").getAttribute("width"),
        isApp ? "700" : "390",
      );
    } else {
      await screen.getByText("Home", { exact: true }).waitFor();
      assert.equal(await clock.innerText(), "00:00");
    }
    playIcon ??= await toggle.innerHTML();
    for (let play = 0; play < 2; play++) {
      await toggle.click();
      await screen
        .getByText("Home updated", { exact: true })
        .waitFor({ timeout: 3500 });
      await screen.getByText("Second capture", { exact: true }).waitFor();
      await screen.getByText(finalLabel, { exact: true }).waitFor();
      await waitForPlay();
    }
    const progress = player.locator(".rr-progress");
    const box = await progress.boundingBox();
    await progress.click({ position: { x: box.width / 4, y: box.height / 2 } });
    await screen.getByText("Home updated", { exact: true }).waitFor();
    assert.equal(await player.locator("iframe").getAttribute("width"), "390");
    console.log(
      framework,
      issue ? "issue clip" : "session",
      "passed both plays",
    );
    await page.close();
  }
} finally {
  await browser.close();
}
