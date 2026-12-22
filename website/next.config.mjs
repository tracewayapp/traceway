import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";

function computeImageAssetHash() {
  const hash = crypto.createHash("sha1");
  const roots = ["public/images", "public/blog", "public/videos"];
  const files = [];

  function walk(dir) {
    if (!fs.existsSync(dir)) return;
    for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
      const full = path.join(dir, entry.name);
      if (entry.isDirectory()) walk(full);
      else if (/\.(png|jpe?g|webp)$/i.test(entry.name)) files.push(full);
    }
  }

  for (const root of roots) walk(root);
  files.sort();
  for (const file of files) {
    hash.update(file);
    hash.update(fs.readFileSync(file));
  }
  return hash.digest("hex").slice(0, 8);
}

const IMG_HASH = computeImageAssetHash();

/** @type {import('next').NextConfig} */
const nextConfig = {
  output: "export",
  env: {
    NEXT_PUBLIC_IMG_HASH: IMG_HASH,
  },
  images: {
    loader: "custom",
    loaderFile: "./lib/image-loader.ts",
    deviceSizes: [640, 750, 960, 1280, 1920],
    imageSizes: [96, 256, 384, 512],
  },
  experimental: {
    inlineCss: true,
  },
};

export default nextConfig;
