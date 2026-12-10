"use client";

import { usePathname } from "next/navigation";

// Pages rebuilt in the new design carry no holiday decorations, including the header's and footer's.
const UNDECORATED_ROUTES = new Set([
  "/product/agent-skills",
  "/product/mcp",
  "/product/symbolication",
  "/product/cli",
  "/benchmarks",
  "/cloud",
  "/contact",
]);

export function HolidayOnRoute({ children }: { children: React.ReactNode }) {
  const pathname = (usePathname() ?? "")
    .replace(/\.html$/, "")
    .replace(/\/$/, "");
  return UNDECORATED_ROUTES.has(pathname) ? null : children;
}
