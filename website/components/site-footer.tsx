import Link from "next/link";
import Image from "next/image";
import { Github } from "lucide-react";
import { DiscordIcon } from "@/components/discord-icon";
import { GITHUB_URL, DISCORD_URL } from "@/lib/links";
import { ConnectAgentDialog } from "@/components/agents/connect-agent";
import { CookieSettingsLink } from "@/components/cookie-settings-link";
import { Holiday } from "@/components/holiday";
import { HolidayOnRoute } from "@/components/holiday-on-route";

type Column = {
  heading: string;
  links: { label: string; href: string; external?: boolean }[];
};

const COLUMNS: Column[] = [
  {
    heading: "Observe",
    links: [
      { label: "Logs, traces & metrics", href: "/product/observability" },
      { label: "Logs", href: "/product/logs" },
      { label: "Traces", href: "/product/traces" },
      { label: "Metrics", href: "/product/metrics" },
      { label: "Errors", href: "/product/stack-traces" },
      { label: "Symbolicator", href: "/product/symbolication" },
      { label: "Real user monitoring", href: "/product/rum" },
      { label: "Session replay", href: "/product/session-replay" },
      { label: "Flutter session replay", href: "/product/flutter-session-replay" },
      { label: "AI tracing", href: "/product/ai-tracing" },
    ],
  },
  {
    heading: "Respond",
    links: [
      { label: "Monitors & status pages", href: "/product/monitors" },
      { label: "SLOs", href: "/product/slos" },
      { label: "On-call", href: "/product/on-call" },
      { label: "Fleet overview", href: "/product/fleet" },
    ],
  },
  {
    heading: "Share & automate",
    links: [
      { label: "Embedded dashboards", href: "/product/embedded-dashboards" },
      { label: "Dashboards as code", href: "/product/dashboards" },
      { label: "AI agents", href: "/product/agents" },
      { label: "MCP server", href: "/product/mcp" },
      { label: "Agent skills", href: "/product/agent-skills" },
      { label: "CLI", href: "/product/cli" },
    ],
  },
  {
    heading: "Resources",
    links: [
      { label: "Blog", href: "/blog" },
      { label: "Releases", href: "/releases" },
      { label: "AI SRE Bench", href: "/benchmarks" },
      { label: "Can't my AI just do this?", href: "/cant-my-ai-just-do-this" },
      { label: "Docs", href: "https://docs.tracewayapp.com/client", external: true },
      { label: "GitHub", href: GITHUB_URL, external: true },
      { label: "Discord", href: DISCORD_URL, external: true },
    ],
  },
  {
    heading: "Company",
    links: [
      { label: "Pricing", href: "/cloud" },
      { label: "Services", href: "/services" },
      { label: "Self-hosted", href: "/self-hosted" },
      { label: "Contact", href: "/contact" },
      { label: "Privacy Policy", href: "/privacy-policy" },
      { label: "Terms of Use", href: "/terms-of-use" },
      { label: "Data Processing Addendum", href: "/dpa" },
    ],
  },
];

export function SiteFooter() {
  const year = new Date().getFullYear();
  return (
    <footer
      className="relative"
      style={{ borderTop: "1px solid var(--hair)", padding: "50px 0 40px" }}
    >
      {/* A snowy street that sits on the footer's top border. */}
      <div className="wrap relative">
        <HolidayOnRoute>
          <Holiday
            src="/holiday/snowy-roofline.svg"
            width={256}
            height={60}
            className="absolute right-7 -top-[94px] w-[208px]"
          />
        </HolidayOnRoute>
      </div>
      <div className="wrap">
        <div className="footer-grid grid gap-10 md:gap-9 grid-cols-2 md:grid-cols-[1.2fr_repeat(5,1fr)]">
          <div className="col-span-2 md:col-span-1">
            <Link href="/" className="inline-flex items-center gap-2">
              <Image
                src="/images/logo.png"
                alt="Traceway"
                width={120}
                height={28}
                className="logo-img h-6 w-auto"
              />
            </Link>
            <p
              className="mt-4 text-[13px] leading-relaxed max-w-xs"
              style={{ color: "var(--fg-2)", fontFamily: "var(--font-mono)" }}
            >
              Observability that tells you what to fix first. Open source.
              Self-host or cloud.
            </p>
            <div className="mt-5 flex items-center gap-2">
              <Link
                href={GITHUB_URL}
                target="_blank"
                rel="noopener noreferrer"
                className="h-8 w-8 inline-flex items-center justify-center rounded-md text-[color:var(--fg-2)] hover:text-[color:var(--fg-0)] hover:bg-[color:var(--ink-2)] transition-colors"
                aria-label="GitHub"
              >
                <Github className="h-4 w-4" />
              </Link>
              <Link
                href={DISCORD_URL}
                target="_blank"
                rel="noopener noreferrer"
                className="h-8 w-8 inline-flex items-center justify-center rounded-md text-[color:var(--fg-2)] hover:text-[color:var(--fg-0)] hover:bg-[color:var(--ink-2)] transition-colors"
                aria-label="Discord"
              >
                <DiscordIcon className="h-4 w-4" />
              </Link>
            </div>
          </div>

          {COLUMNS.map((col) => (
            <div key={col.heading}>
              <p
                className="mb-3 text-[11px] uppercase tracking-[.1em] font-medium"
                style={{ color: "var(--fg-2)", fontFamily: "var(--font-mono)" }}
              >
                {col.heading}
              </p>
              <ul className="flex flex-col gap-1.5">
                {col.links.map((l) => (
                  <li key={l.href}>
                    <Link
                      href={l.href}
                      {...(l.external
                        ? { target: "_blank", rel: "noopener noreferrer", prefetch: false }
                        : {})}
                      className="text-[13px] inline-block py-1 transition-colors hover:text-[color:var(--fg-0)]"
                      style={{ color: "var(--fg-1)" }}
                    >
                      {l.label}
                    </Link>
                  </li>
                ))}
                {col.heading === "Share & automate" ? (
                  <li>
                    <ConnectAgentDialog>
                      <button
                        type="button"
                        className="text-[13px] inline-block py-1 transition-colors hover:text-[color:var(--fg-0)] cursor-pointer"
                        style={{ color: "var(--fg-1)" }}
                      >
                        Connect your agent
                      </button>
                    </ConnectAgentDialog>
                  </li>
                ) : null}
                {col.heading === "Legal" ? (
                  <li>
                    <CookieSettingsLink
                      className="text-[13px] inline-block py-1 transition-colors hover:text-[color:var(--fg-0)] cursor-pointer"
                      style={{ color: "var(--fg-1)" }}
                    />
                  </li>
                ) : null}
              </ul>
            </div>
          ))}
        </div>

        <div
          className="mt-10 pt-6 flex flex-col sm:flex-row sm:items-center sm:justify-between gap-3"
          style={{ borderTop: "1px solid var(--hair)" }}
        >
          <p
            className="text-[11px] uppercase tracking-[.08em]"
            style={{ color: "var(--fg-3)", fontFamily: "var(--font-mono)" }}
          >
            © {year} Traceway. All rights reserved.
          </p>
          <p
            className="text-[11px] uppercase tracking-[.08em]"
            style={{ color: "var(--fg-3)", fontFamily: "var(--font-mono)" }}
          >
            Built with OpenTelemetry · ClickHouse · Go
          </p>
        </div>
      </div>
    </footer>
  );
}
