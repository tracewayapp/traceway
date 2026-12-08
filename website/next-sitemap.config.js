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
    if (path.startsWith("/product/") || path === "/cloud" || path === "/services") {
      return { loc: path, priority: 0.9, changefreq: "weekly" };
    }
    if (path === "/blog" || path.startsWith("/blog/")) {
      return { loc: path, priority: 0.7, changefreq: path === "/blog" ? "weekly" : "monthly" };
    }
    if (path === "/releases") {
      return { loc: path, priority: 0.3, changefreq: "weekly" };
    }
    if (path.startsWith("/releases/")) {
      return { loc: path, priority: 0.1, changefreq: "yearly" };
    }
    return { loc: path, priority: 0.5, changefreq: "monthly" };
  },
  exclude: ["/product/session-replay", "/giving/verify"],
  outDir: "./out",
};
