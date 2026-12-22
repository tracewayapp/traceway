/** @type {import('next').NextConfig} */
const nextConfig = {
  output: "export",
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
