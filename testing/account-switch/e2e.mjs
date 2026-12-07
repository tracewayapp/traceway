import assert from "node:assert/strict";
import { chromium } from "../shop/traffic/node_modules/playwright/index.mjs";

const origin = process.env.DASHBOARD_URL ?? "http://127.0.0.1:5180";
const browser = await chromium.launch({
  executablePath: process.env.CHROMIUM_PATH,
});
const page = await browser.newPage();
const errors = [];
page.on("pageerror", (error) => errors.push(error.message));
const denied = [];
const loadedProjects = [];

function bundle(token, organizationId) {
  return {
    token,
    projects: [
      {
        id: token,
        name: token,
        organizationId,
        framework: "opentelemetry",
        role: "owner",
      },
    ],
    organizations: [
      { id: organizationId, name: token, role: "owner", timezone: "UTC" },
    ],
  };
}

const a = bundle("project-a", 1);
const b = bundle("project-b", 2);
let bBundle = b;

try {
  await page.route("**/api/**", async (route) => {
    const req = route.request();
    const url = new URL(req.url());
    const account =
      req.headers().authorization === "Bearer project-a" ? a : bBundle;
    let json = {};
    switch (url.pathname) {
      case "/api/auth/providers":
        json = { providers: ["google"] };
        break;
      case "/api/has-organizations":
        json = { hasOrganizations: true };
        break;
      case "/api/login":
        json = a;
        break;
      case "/api/auth/start/google":
        return route.fulfill({
          status: 302,
          headers: { location: "/auth/callback#token=project-b" },
        });
      case "/api/me/login-bundle":
        json = account;
        break;
      case "/api/projects":
        json = account.projects;
        break;
      case "/api/dashboards/starred":
        json = [];
        break;
      case "/api/dashboard/overview":
        json = { hasData: false };
        break;
      case "/api/exception-stack-traces":
        if (url.searchParams.get("projectId") !== account.projects[0].id) {
          denied.push(url.searchParams.get("projectId"));
          return route.fulfill({
            status: 403,
            json: { error: "Access denied" },
          });
        }
        loadedProjects.push(account.projects[0].id);
        const timestamp = new Date().toISOString();
        json = {
          data: [
            {
              exceptionHash: "fixture",
              stackTrace: "Error: checkout in " + account.projects[0].id,
              firstSeen: timestamp,
              lastSeen: timestamp,
              count: 1,
              hourlyTrend: [],
            },
          ],
          pagination: { total: 1, totalPages: 1 },
        };
        break;
    }
    await route.fulfill({ json });
  });

  async function passwordLogin() {
    await page.getByLabel("Email", { exact: true }).fill("a@example.test");
    await page.getByLabel("Password", { exact: true }).fill("test");
    await page.getByRole("button", { name: "Login", exact: true }).click();
  }
  async function logout() {
    await page.getByTitle("Logout").click();
    await page.getByRole("button", { name: "Continue with Google" }).waitFor();
    return new URL(page.url()).searchParams.get("returnTo");
  }

  await page.goto(origin + "/login");
  await passwordLogin();
  await page.waitForURL((url) => url.searchParams.get("projectId") === a.token);
  await page.goto(origin + "/issues?projectId=project-a&preset=24h");
  await page.getByText("checkout in project-a", { exact: true }).waitFor();
  const returnTo = await logout();
  await page.getByRole("button", { name: "Continue with Google" }).click();
  await page.waitForURL((url) => url.searchParams.get("projectId") === b.token);
  assert.equal(returnTo, null);
  assert.equal(new URL(page.url()).pathname, "/");
  assert.deepEqual(denied, []);

  await page.goto(
    origin + "/issues?projectId=project-b&preset=24h&search=checkout",
  );
  await page.getByText("checkout in project-b", { exact: true }).waitFor();
  bBundle = { ...b, projects: [{ ...b.projects[0], id: "replacement" }] };
  await page.getByPlaceholder("Search exceptions...").press("Enter");
  await page.waitForURL(
    (url) => url.searchParams.get("projectId") === "replacement",
  );
  await page.getByText("checkout in replacement", { exact: true }).waitFor();
  assert.deepEqual(denied, ["project-b"]);
  assert.equal(loadedProjects.at(-1), "replacement");
  assert.equal(new URL(page.url()).searchParams.get("search"), "checkout");

  assert.equal(await logout(), null);
  await passwordLogin();
  await page.waitForURL(
    (url) =>
      url.pathname === "/" && url.searchParams.get("projectId") === a.token,
  );
  assert.deepEqual(errors, []);
} finally {
  await browser.close();
}
