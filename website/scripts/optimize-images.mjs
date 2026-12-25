import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import sharp from "sharp";

const OUT_DIR = path.resolve("out");
const PUBLIC_DIR = path.resolve("public");
const CACHE_DIR = path.resolve(".next/cache/img");

// Must match deviceSizes + imageSizes in next.config.mjs.
const ALL_WIDTHS = [96, 256, 384, 512, 640, 750, 960, 1280, 1920];
const CONCURRENCY = 8;

const IMG_URL_RE = /\/_img\/([a-z0-9]+)\/(\d+)(\/[^"'\s,>\\]+\.(?:png|jpe?g|webp))\.webp/gi;
const CLIENT_ASSET_RE = /\/(?:images|blog|videos)\/[^"'`\s\\<>]+\.(?:png|jpe?g|webp)/gi;

function walk(dir, filter, results = []) {
  if (!fs.existsSync(dir)) return results;
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      walk(full, filter, results);
    } else if (filter(entry.name)) {
      results.push(full);
    }
  }
  return results;
}

function addTarget(targets, origPath, width) {
  let set = targets.get(origPath);
  if (!set) {
    set = new Set();
    targets.set(origPath, set);
  }
  set.add(width);
}

async function processJob({ imgHash, origPath, width }) {
  const srcPath = path.join(PUBLIC_DIR, origPath);
  if (!fs.existsSync(srcPath)) {
    return { status: "missing" };
  }

  const stat = fs.statSync(srcPath);
  const hash = crypto
    .createHash("sha1")
    .update(`${origPath}|${stat.mtimeMs}|${stat.size}|${width}|v2`)
    .digest("hex");
  const cachePath = path.join(CACHE_DIR, `${hash}.webp`);
  const destPath = path.join(OUT_DIR, "_img", imgHash, String(width), `${origPath}.webp`);
  fs.mkdirSync(path.dirname(destPath), { recursive: true });

  if (fs.existsSync(cachePath)) {
    fs.copyFileSync(cachePath, destPath);
    return { status: "cached" };
  }

  const meta = await sharp(srcPath).metadata();
  const lower = origPath.toLowerCase();
  const isSmallPng =
    lower.endsWith(".png") &&
    (meta.width ?? 0) > 0 &&
    (meta.width ?? 0) <= 256;
  const isJpeg = lower.endsWith(".jpg") || lower.endsWith(".jpeg");

  let pipeline = sharp(srcPath).resize({
    width,
    withoutEnlargement: true,
  });

  if (isSmallPng) {
    pipeline = pipeline.webp({ lossless: true, effort: 4 });
  } else if (isJpeg) {
    pipeline = pipeline.webp({ quality: 75, effort: 4 });
  } else {
    pipeline = pipeline.webp({ quality: 80, effort: 4 });
  }

  const buf = await pipeline.toBuffer();
  fs.writeFileSync(cachePath, buf);
  fs.writeFileSync(destPath, buf);
  return { status: "generated" };
}

async function main() {
  const start = Date.now();
  fs.mkdirSync(CACHE_DIR, { recursive: true });

  const targets = new Map();
  let imgHash = "v1";

  for (const htmlFile of walk(OUT_DIR, (n) => n.endsWith(".html"))) {
    const content = fs.readFileSync(htmlFile, "utf8");
    for (const m of content.matchAll(IMG_URL_RE)) {
      imgHash = m[1];
      addTarget(targets, m[3], Number(m[2]));
    }
  }

  const chunksDir = path.join(OUT_DIR, "_next", "static", "chunks");
  for (const jsFile of walk(chunksDir, (n) => n.endsWith(".js"))) {
    const content = fs.readFileSync(jsFile, "utf8");
    for (const m of content.matchAll(IMG_URL_RE)) {
      imgHash = m[1];
      addTarget(targets, m[3], Number(m[2]));
    }
    for (const m of content.matchAll(CLIENT_ASSET_RE)) {
      const origPath = m[0];
      if (!fs.existsSync(path.join(PUBLIC_DIR, origPath))) continue;
      for (const w of ALL_WIDTHS) {
        addTarget(targets, origPath, w);
      }
    }
  }

  const jobs = [];
  for (const [origPath, widths] of targets) {
    for (const width of widths) {
      jobs.push({ imgHash, origPath, width });
    }
  }

  let generated = 0;
  let cached = 0;
  let missing = 0;
  let cursor = 0;

  async function worker() {
    while (cursor < jobs.length) {
      const job = jobs[cursor++];
      const res = await processJob(job);
      if (res.status === "generated") generated++;
      else if (res.status === "cached") cached++;
      else missing++;
    }
  }

  await Promise.all(Array.from({ length: CONCURRENCY }, () => worker()));
  const elapsed = ((Date.now() - start) / 1000).toFixed(2);
  console.log(
    `[optimize-images] ${jobs.length} WebP variants (${generated} generated, ${cached} cached${missing ? `, ${missing} missing` : ""}) in ${elapsed}s`,
  );
  if (missing > 0) {
    process.exit(1);
  }
}

main().catch((err) => {
  console.error("[optimize-images] failed:", err);
  process.exit(1);
});
