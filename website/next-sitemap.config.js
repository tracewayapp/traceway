/** @type {import('next-sitemap').IConfig} */
module.exports = {
  siteUrl: "https://tracewayapp.com",
  generateRobotsTxt: true,
  generateIndexSitemap: false,
  autoLastmod: false,
  transform: async (_, path) => {
    if (path === "/") {
      return { loc: path, priority: 1, changefreq: "weekly" };
    }
    if (
      path.startsWith("/product/") ||
      path === "/cloud" ||
      path === "/services" ||
      path === "/self-hosted"
    ) {
      return { loc: path, priority: 0.9, changefreq: "weekly" };
    }
    if (path === "/blog" || path.startsWith("/blog/") || path === "/benchmarks") {
      return {
        loc: path,
        priority: 0.8,
        changefreq: path === "/blog" ? "weekly" : "monthly",
      };
    }
    if (path === "/releases") {
      return { loc: path, priority: 0.3, changefreq: "weekly" };
    }
    return { loc: path, priority: 0.5, changefreq: "monthly" };
  },
  exclude: ["/blog/*.xml", "/releases/*", "/giving/verify"],
  outDir: "./out",
};
