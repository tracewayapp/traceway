"use client";

import { useState, useRef, useEffect, useCallback } from "react";
import Link from "next/link";
import Image from "next/image";
import {
  Github,
  ChevronDown,
  Network,
  Video,
  Bug,
  Workflow,
  Bot,
  LayoutDashboard,
  PhoneCall,
  Radar,
  Boxes,
  Goal,
  AppWindow,
} from "lucide-react";
import { MobileNav } from "@/components/mobile-nav";
import { Holiday } from "@/components/holiday";
import { HolidayOnRoute } from "@/components/holiday-on-route";
import { DiscordIcon } from "@/components/discord-icon";
import { cn } from "@/lib/utils";
import { GITHUB_URL, DISCORD_URL } from "@/lib/links";

type NavItem = {
  title: string;
  description: string;
  href: string;
  icon: typeof Network;
};

export const OBSERVE: NavItem[] = [
  {
    title: "Logs, traces & metrics",
    description: "One OpenTelemetry endpoint, with the span explorer on top.",
    href: "/product/observability",
    icon: Network,
  },
  {
    title: "Errors",
    description: "Grouped stack traces from every backend, browser and app.",
    href: "/product/stack-traces",
    icon: Bug,
  },
  {
    title: "Real user monitoring",
    description: "Web and mobile speed, Core Web Vitals, and crashes.",
    href: "/product/rum",
    icon: Video,
  },
  {
    title: "Session replay",
    description: "Privacy-first web, Flutter, iOS, and Android replay.",
    href: "/product/session-replay",
    icon: Video,
  },
  {
    title: "AI tracing",
    description: "LLM cost, tokens, latency, conversations.",
    href: "/product/ai-tracing",
    icon: Workflow,
  },
];

export const RESPOND: NavItem[] = [
  {
    title: "Monitors & status pages",
    description: "Uptime checks, status pages, incidents, and post-mortems.",
    href: "/product/monitors",
    icon: Radar,
  },
  {
    title: "SLOs",
    description: "Error budgets and burn-rate alerts over any indicator.",
    href: "/product/slos",
    icon: Goal,
  },
  {
    title: "On-call",
    description: "Rotating schedules, escalation policies, real paging.",
    href: "/product/on-call",
    icon: PhoneCall,
  },
  {
    title: "Fleet overview",
    description: "Every server, cluster, and project on one page.",
    href: "/product/fleet",
    icon: Boxes,
  },
];

export const SHARE: NavItem[] = [
  {
    title: "Embedded dashboards",
    description: "Your customers see their own metrics in your app.",
    href: "/product/embedded-dashboards",
    icon: AppWindow,
  },
  {
    title: "Dashboards as code",
    description: "JSON dashboards you version and share, PromQL compatible.",
    href: "/product/dashboards",
    icon: LayoutDashboard,
  },
  {
    title: "AI agents",
    description: "MCP server, agent skills and CLI for your coding agent.",
    href: "/product/agents",
    icon: Bot,
  },
];

export const RESOURCES: Omit<NavItem, "icon">[] = [
  {
    title: "Blog",
    description: "How we build Traceway and what we learn running it.",
    href: "/blog",
  },
  {
    title: "Self-hosted",
    description: "Run one MIT-licensed Docker container on your own server.",
    href: "/self-hosted",
  },
  {
    title: "Releases",
    description: "Every release and what changed in it.",
    href: "/releases",
  },
  {
    title: "AI SRE Bench",
    description: "AI models ranked on real production incidents.",
    href: "/benchmarks",
  },
];

const TOP_LINK =
  "h-9 px-3 rounded-md inline-flex items-center text-[14px] font-medium transition-colors text-[color:var(--fg-1)] hover:text-[color:var(--fg-0)] hover:bg-[color:var(--ink-2)]";

function useHoverMenu() {
  const [open, setOpen] = useState(false);
  const timeoutRef = useRef<NodeJS.Timeout | null>(null);
  const ref = useRef<HTMLDivElement>(null);

  const onEnter = useCallback(() => {
    if (timeoutRef.current) clearTimeout(timeoutRef.current);
    setOpen(true);
  }, []);

  const onLeave = useCallback(() => {
    timeoutRef.current = setTimeout(() => setOpen(false), 150);
  }, []);

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.key === "Escape") setOpen(false);
    };
    const onClick = (e: MouseEvent) => {
      if (!ref.current) return;
      if (!ref.current.contains(e.target as Node)) setOpen(false);
    };
    document.addEventListener("keydown", onKey);
    document.addEventListener("mousedown", onClick);
    return () => {
      document.removeEventListener("keydown", onKey);
      document.removeEventListener("mousedown", onClick);
      if (timeoutRef.current) clearTimeout(timeoutRef.current);
    };
  }, []);

  return { open, setOpen, ref, onEnter, onLeave };
}

function MenuButton({ open, children }: { open: boolean; children: React.ReactNode }) {
  return (
    <button
      type="button"
      className={cn(
        "inline-flex items-center gap-1.5 h-9 px-3 rounded-md text-[14px] font-medium transition-colors",
        "text-[color:var(--fg-1)] hover:text-[color:var(--fg-0)] hover:bg-[color:var(--ink-2)]",
        open && "text-[color:var(--fg-0)] bg-[color:var(--ink-2)]",
      )}
      style={{ fontFamily: "var(--font-display)" }}
      aria-expanded={open}
    >
      {children}
      <ChevronDown
        className={cn("size-3 transition-transform opacity-60", open && "rotate-180")}
      />
    </button>
  );
}

function MenuPanel({
  open,
  className,
  children,
}: {
  open: boolean;
  className?: string;
  children: React.ReactNode;
}) {
  return (
    <div
      className={cn(
        "absolute top-full left-0 mt-2 max-w-[calc(100vw-1.5rem)] max-h-[calc(100dvh-4.5rem)] overflow-x-hidden overflow-y-auto overscroll-contain rounded-[14px]",
        "transition-all duration-150",
        open
          ? "opacity-100 translate-y-0 pointer-events-auto"
          : "opacity-0 -translate-y-1 pointer-events-none",
        className,
      )}
      style={{
        background: "var(--ink-2)",
        border: "1px solid var(--hair-2)",
        boxShadow: "0 24px 50px -28px rgba(0,0,0,0.8)",
      }}
    >
      {children}
    </div>
  );
}

export function SiteHeader() {
  const {
    open: productOpen,
    setOpen: setProductOpen,
    ref: productRef,
    onEnter: onProductEnter,
    onLeave: onProductLeave,
  } = useHoverMenu();
  const {
    open: resourcesOpen,
    setOpen: setResourcesOpen,
    ref: resourcesRef,
    onEnter: onResourcesEnter,
    onLeave: onResourcesLeave,
  } = useHoverMenu();
  const closeProduct = () => setProductOpen(false);

  return (
    <nav
      className="site-nav sticky top-0 z-50 border-b transition-colors"
      style={{
        borderColor: "var(--hair)",
        background: "var(--ink-0)",
      }}
    >
      <div className="wrap flex h-16 items-center justify-between">
        <div className="flex items-center gap-6">
          <Link
            href="/"
            className="flex items-center gap-2"
            aria-label="Traceway home"
          >
            <Image
              src="/images/logo.png"
              alt="Traceway"
              width={120}
              height={32}
              className="logo-img h-7 w-auto"
              priority
            />
          </Link>

          <div className="hidden md:flex phone-landscape:hidden items-center gap-1">
            <div
              ref={productRef}
              className="relative"
              onMouseEnter={onProductEnter}
              onMouseLeave={onProductLeave}
            >
              <MenuButton open={productOpen}>Product</MenuButton>

              <MenuPanel open={productOpen} className="w-[600px] lg:w-[1000px]">
                <div className="grid grid-cols-2 gap-x-9 gap-y-7 p-6 lg:grid-cols-[1fr_1fr_1fr_260px]">
                  <NavColumn eyebrow="Observe" items={OBSERVE} onNavigate={closeProduct} />
                  <NavColumn eyebrow="Respond" items={RESPOND} onNavigate={closeProduct} />
                  <NavColumn eyebrow="Share & automate" items={SHARE} onNavigate={closeProduct} />
                  <Link
                    href="/product/embedded-dashboards"
                    onClick={closeProduct}
                    className="group hidden overflow-hidden rounded-xl transition-colors lg:block"
                    style={{
                      background: "var(--ink-1)",
                      border: "1px solid var(--hair)",
                    }}
                  >
                    {productOpen ? (
                      /* eslint-disable-next-line @next/next/no-img-element */
                      <img
                        src="/images/dashboards-customer-embed.webp"
                        alt=""
                        width={260}
                        height={140}
                        loading="lazy"
                        decoding="async"
                        className="block w-full"
                        style={{
                          height: 140,
                          objectFit: "cover",
                          objectPosition: "left top",
                        }}
                      />
                    ) : (
                      <div style={{ height: 140 }} aria-hidden="true" />
                    )}
                    <div className="p-4">
                      <MenuEyebrow>Featured</MenuEyebrow>
                      <div
                        className="mt-2 text-[15px] font-semibold"
                        style={{
                          fontFamily: "var(--font-body)",
                          color: "var(--fg-0)",
                          letterSpacing: "-0.01em",
                        }}
                      >
                        Embedded dashboards
                      </div>
                      <p
                        className="mt-1 text-[13px] leading-snug"
                        style={{
                          fontFamily: "var(--font-body)",
                          color: "var(--fg-2)",
                        }}
                      >
                        Put a live Traceway dashboard inside your own admin panel.
                      </p>
                    </div>
                  </Link>
                </div>

                <div
                  className="flex items-center justify-between gap-4 px-6 py-4"
                  style={{
                    borderTop: "1px solid var(--hair)",
                    background: "var(--ink-1)",
                  }}
                >
                  <div>
                    <MenuEyebrow>Open source</MenuEyebrow>
                    <p
                      className="mt-1 text-[13px]"
                      style={{
                        fontFamily: "var(--font-body)",
                        color: "var(--fg-1)",
                      }}
                    >
                      MIT-licensed. Self-host in minutes or start free in the
                      cloud.
                    </p>
                  </div>
                  <Link
                    href={GITHUB_URL}
                    target="_blank"
                    rel="noopener noreferrer"
                    onClick={closeProduct}
                    className="btn btn-accent btn-sm shrink-0"
                  >
                    <Github className="h-4 w-4" />
                    Star on GitHub
                  </Link>
                </div>
              </MenuPanel>
            </div>

            <Link href="/cloud" className={TOP_LINK} style={{ fontFamily: "var(--font-display)" }}>
              Pricing
            </Link>
            <Link
              href="/services"
              className={cn(TOP_LINK, "hidden lg:inline-flex")}
              style={{ fontFamily: "var(--font-display)" }}
            >
              Services
            </Link>
            <Link
              href="https://docs.tracewayapp.com/client"
              target="_blank"
              rel="noopener noreferrer"
              className={TOP_LINK}
              style={{ fontFamily: "var(--font-display)" }}
            >
              Docs
            </Link>

            <div
              ref={resourcesRef}
              className="relative"
              onMouseEnter={onResourcesEnter}
              onMouseLeave={onResourcesLeave}
            >
              <MenuButton open={resourcesOpen}>Resources</MenuButton>
              <MenuPanel open={resourcesOpen} className="w-[340px]">
                <div className="flex flex-col p-3">
                  {RESOURCES.map((item) => (
                    <Link
                      key={item.href}
                      href={item.href}
                      onClick={() => setResourcesOpen(false)}
                      className="block rounded-md px-3 py-2.5 transition-colors hover:bg-[color:rgba(255,255,255,0.04)]"
                    >
                      <span>
                        <span
                          className="block text-[15px] font-medium text-[color:var(--fg-0)]"
                          style={{ fontFamily: "var(--font-body)", letterSpacing: "-0.01em" }}
                        >
                          {item.title}
                        </span>
                        <span
                          className="mt-0.5 block text-[13px] leading-snug text-[color:var(--fg-2)]"
                          style={{ fontFamily: "var(--font-body)" }}
                        >
                          {item.description}
                        </span>
                      </span>
                    </Link>
                  ))}
                </div>
              </MenuPanel>
            </div>
          </div>
        </div>

        <div className="hidden md:flex phone-landscape:hidden items-center gap-3">
          <HolidayOnRoute>
            <Link
              href="/giving"
              title="Your next coffee is on us"
              className="holiday hidden xl:block rounded-md transition-transform hover:scale-110"
            >
              <Holiday
                src="/holiday/peppermint-cocoa.svg"
                width={100}
                height={100}
                className="size-9"
              />
              <span className="sr-only">Your next coffee is on us</span>
            </Link>
          </HolidayOnRoute>
          <Link
            href={GITHUB_URL}
            target="_blank"
            rel="noopener noreferrer"
            className="inline-flex items-center justify-center h-8 w-8 rounded-md text-[color:var(--fg-2)] hover:text-[color:var(--fg-0)] hover:bg-[color:var(--ink-2)] transition-colors"
          >
            <Github className="h-4 w-4" />
            <span className="sr-only">GitHub</span>
          </Link>
          <Link
            href={DISCORD_URL}
            target="_blank"
            rel="noopener noreferrer"
            className="inline-flex items-center justify-center h-8 w-8 rounded-md text-[color:var(--fg-2)] hover:text-[color:var(--fg-0)] hover:bg-[color:var(--ink-2)] transition-colors"
          >
            <DiscordIcon className="h-4 w-4" />
            <span className="sr-only">Discord</span>
          </Link>
          <Link
            href="https://cloud.tracewayapp.com/login"
            className="h-9 px-4 inline-flex items-center whitespace-nowrap text-[14px] font-medium rounded-md transition-colors text-[color:var(--fg-1)] hover:text-[color:var(--fg-0)] hover:bg-[color:var(--ink-2)]"
            style={{ fontFamily: "var(--font-display)" }}
          >
            Sign in
          </Link>
          <Link
            href="https://cloud.tracewayapp.com/register"
            className="btn btn-accent btn-sm"
          >
            Get started
          </Link>
        </div>

        <MobileNav
          resources={RESOURCES}
          sections={[
            { eyebrow: "Observe", items: OBSERVE },
            { eyebrow: "Respond", items: RESPOND },
            { eyebrow: "Share & automate", items: SHARE },
          ]}
        />
      </div>
    </nav>
  );
}

function MenuEyebrow({ children }: { children: React.ReactNode }) {
  return (
    <div
      className="text-[13.5px] font-medium uppercase tracking-[0.16em]"
      style={{ fontFamily: "var(--font-mono)", color: "var(--fg-3)" }}
    >
      {children}
    </div>
  );
}

function NavColumn({
  eyebrow,
  items,
  onNavigate,
}: {
  eyebrow: string;
  items: NavItem[];
  onNavigate?: () => void;
}) {
  return (
    <div>
      <MenuEyebrow>{eyebrow}</MenuEyebrow>
      <div className="mt-5 flex flex-col">
        {items.map((item) => (
          <Link
            key={item.href}
            href={item.href}
            onClick={onNavigate}
            className="-mx-2 block whitespace-nowrap rounded-md px-2 py-[9px] text-[15px] font-medium transition-colors text-[color:var(--fg-1)] hover:text-[color:var(--fg-0)] hover:bg-[color:rgba(255,255,255,0.04)]"
            style={{ fontFamily: "var(--font-body)", letterSpacing: "-0.01em" }}
          >
            {item.title}
          </Link>
        ))}
      </div>
    </div>
  );
}
