// Run against the local website with node testing/website/giving.mjs http://localhost:3000
import assert from "node:assert/strict";

const { chromium } = await import(
  process.env.PLAYWRIGHT_MODULE ?? "../shop/traffic/node_modules/playwright/index.mjs"
);
const url = new URL("/giving", process.argv[2] ?? "http://localhost:3000").href;
const browser = await chromium.launch({ executablePath: process.env.CHROMIUM_PATH });
try {
  const page = await browser.newPage();
  const recipient = { name: "Sam", email: "sam@example.com" };
  const reviews = [];
  await page.route("**/api/giving/**", async (route) => {
    const request = route.request();
    const path = new URL(request.url()).pathname;
    const body = request.postDataJSON();
    if (path === "/api/giving/invite") {
      return body.invite === "valid"
        ? route.fulfill({ json: recipient })
        : route.fulfill({ status: 404, json: {} });
    }
    if (path === "/api/giving/verify") {
      return route.fulfill({ status: 410, json: { error: "This offer has ended." } });
    }
    assert.equal(path, "/api/giving/testimonials");
    reviews.push(body);
    await route.fulfill({ status: 202, json: { ok: true } });
  });

  await page.goto(url);
  const main = page.getByRole("main");
  assert.match(await main.innerText(), /invite-only/);
  assert.match(await main.innerText(), /\$5/);
  assert.equal(await main.locator('a[href^="mailto:dusan@tracewayapp.com"]').count(), 1);
  assert.equal(await main.locator("form").count(), 0);

  await page.goto(url + "#email=sam%40example.com&name=Sam");
  await page.waitForURL(url);
  assert.equal(await main.locator("form").count(), 0);
  await page.goto(url + "#invite=invalid");
  await main.getByRole("alert").waitFor();
  assert.equal(await main.locator("form").count(), 0);

  await page.goto(url + "#invite=valid");
  const input = main.locator("textarea");
  await input.waitFor();
  assert.equal(page.url(), url);
  assert.equal(await main.getByLabel("Name", { exact: true }).inputValue(), recipient.name);
  assert.equal(await main.getByLabel("Invited email").isEditable(), false);
  const send = main.getByRole("button", { name: "Send it" });
  const reject = page.getByRole("button", { name: "Reject all", exact: true });
  if (await reject.isVisible()) await reject.click();

  await input.fill("Short. Very short. Still short.");
  await send.click();
  assert.equal(await input.evaluate((el) => el.validity.tooShort), true);
  await input.fill("The checkout at example.com took 1.5 seconds to load... Where did all that time go?!");
  await send.click();
  await main.getByRole("alert").waitFor();
  assert.equal(reviews.length, 0);

  const body = "Our checkout was slow. A trace showed repeated calls to our database. We fixed it that day!";
  await input.fill(body);
  await send.click();
  await main.getByText("Check your inbox").waitFor();
  assert.deepEqual(reviews, [{ ...recipient, invite: "valid", role: "", body, publishConsent: false }]);
  await page.goto(url + "/verify#token=old");
  await main.getByText("This offer has ended.").waitFor();
  assert.equal(page.url(), url + "/verify");
  console.log("Public notice, invitation checks, validation and submission passed");
} finally {
  await browser.close();
}
