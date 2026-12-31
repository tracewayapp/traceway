// Run against the website export served by wrangler dev with node testing/website/feeds.mjs
import assert from "node:assert/strict";

const { chromium } = await import(
  process.env.PLAYWRIGHT_MODULE ?? "../shop/traffic/node_modules/playwright/index.mjs"
);
const origin = new URL(process.argv[2] ?? "http://localhost:8787").origin;
const site = "https://tracewayapp.com";
const browser = await chromium.launch({ executablePath: process.env.CHROMIUM_PATH });

function readFeed({ xml, format }) {
  const doc = new DOMParser().parseFromString(xml, "application/xml");
  const error = doc.querySelector("parsererror");
  if (error) throw new Error(error.textContent);
  const rss = format === "rss";
  const channel = rss ? doc.querySelector("rss[version='2.0'] > channel") : doc.querySelector("feed");
  const items = Array.from(channel.querySelectorAll(rss ? "item" : "entry"), (entry) => {
    const text = (tag) => entry.getElementsByTagName(tag)[0]?.textContent;
    const link = rss ? text("link") : entry.querySelector("link").getAttribute("href");
    const html = text(rss ? "content:encoded" : "content");
    const template = document.createElement("template");
    template.innerHTML = html ?? "";
    const body = template.content;
    if (!body.children.length || !body.textContent.trim() || body.querySelector("script, iframe")) {
      throw new Error(`Missing or interactive content in ${link}`);
    }
    for (const element of body.querySelectorAll("[href], [src]")) {
      const url = element.getAttribute("href") ?? element.getAttribute("src");
      if (!/^(https?:\/\/|mailto:)/.test(url)) throw new Error(`${link} contains ${url}`);
    }
    return {
      link,
      id: text(rss ? "guid" : "id"),
      title: text("title"),
      date: Date.parse(text(rss ? "pubDate" : "published")),
      author: text(rss ? "dc:creator" : "name"),
      summary: text(rss ? "description" : "summary"),
      html,
    };
  });
  return {
    home: rss
      ? channel.querySelector("link").textContent
      : channel.querySelector('link[rel="alternate"]').getAttribute("href"),
    self: channel.querySelector('link[rel="self"]').getAttribute("href"),
    updated: Date.parse(channel.querySelector(rss ? "lastBuildDate" : "updated").textContent),
    items,
  };
}

try {
  const page = await browser.newPage({ javaScriptEnabled: false, viewport: { width: 360, height: 800 } });
  await page.route("**/*", (route) =>
    route.request().resourceType() === "document" ? route.continue() : route.abort(),
  );
  for (const section of ["/blog", "/releases"]) {
    await page.goto(origin + section);
    const cards = page.locator("main a.blog-post-card, main a.blog-card");
    const posts = await cards.evaluateAll((links) => links.map((a) => ({
      path: a.pathname,
      title: (a.querySelector("h2") ?? a.children[1]).textContent,
      date: (a.querySelector(".blog-post-card-meta") ?? a.firstElementChild).textContent.split(" · ")[0],
    })));
    assert.ok(posts.length > 0, section);
    let items;
    for (const format of ["rss", "atom"]) {
      const path = `${section}/${format}.xml`;
      const type = `application/${format}+xml`;
      const visible = page.locator(`main a[href="${path}"]`);
      assert.ok(await visible.isVisible(), path);
      assert.equal(await visible.getAttribute("type"), type);
      const response = await page.request.get(origin + path, { maxRedirects: 0 });
      assert.equal(response.status(), 200, path);
      assert.equal(response.headers()["content-type"].split(";")[0], type);
      const feed = await page.evaluate(readFeed, { xml: await response.text(), format });
      assert.equal(feed.home, site + section);
      assert.equal(feed.self, site + path);
      assert.equal(feed.items.length, posts.length);
      assert.equal(new Set(feed.items.map((item) => item.id)).size, posts.length);
      assert.equal(feed.updated, feed.items[0].date);
      for (const [i, item] of feed.items.entries()) {
        assert.equal(item.link, site + posts[i].path);
        assert.equal(item.id, item.link);
        assert.equal(item.title, posts[i].title);
        assert.equal(item.date, Date.parse(posts[i].date + " UTC"), item.link);
        assert.ok(item.author, item.link);
        assert.ok(item.summary?.trim(), item.link);
        if (items) assert.equal(item.html, items[i].html, item.link);
      }
      items = feed.items;
    }

    if (section === "/blog") {
      assert.ok(items.some(({ html }) => html.includes("<pre><code")));
      assert.ok(items.some(({ html }) => html.includes("<img ")));
      assert.ok(items.some(({ html, link }) => html.includes(`href="${link}#`)));
    }

    for (const path of [section, posts[0].path]) {
      if (path !== section) await page.goto(origin + path);
      assert.equal(await page.locator('head link[rel="canonical"]').getAttribute("href"), site + path);
      for (const format of ["rss", "atom"]) {
        const tag = page.locator(`head link[rel="alternate"][type="application/${format}+xml"]`);
        assert.equal(await tag.getAttribute("href"), `${site}${section}/${format}.xml`);
      }
    }
    const missing = await page.locator("article.blog-body").evaluate((article, html) => {
      const template = document.createElement("template");
      template.innerHTML = html;
      const clean = (node) => node.textContent.replace(/\s+/g, "");
      const body = clean(template.content);
      const paragraphs = article.querySelectorAll(":scope > p, :scope > ul > li, :scope > ol > li");
      return Array.from(paragraphs, clean).filter((text) => !body.includes(text));
    }, items[0].html);
    assert.deepEqual(missing, [], `Missing content from ${posts[0].path}`);
    console.log(`Checked RSS and Atom discovery and ${posts.length} entries for ${section}.`);
  }
} finally {
  await browser.close();
}
