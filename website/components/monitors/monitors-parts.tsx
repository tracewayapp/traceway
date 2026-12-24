import type { CSSProperties } from "react";
import Image from "next/image";
import Link from "next/link";
import { ArrowRight } from "lucide-react";

import { cn } from "@/lib/utils";
import { MONITORS_HERO, type Split } from "@/components/monitors/monitors-content";

// Shared parts of the monitors page: the light captures, CSS crops of them, the drawn Playwright spec,
// the two-tone heading and the hero buttons.

export type Img = { src: string; width: number; height: number; alt: string };
export type Rect = { x: number; y: number; w: number; h: number };
export type CropSpec = { img: Img; rect: Rect; alt: string };

const DIR = "/images/monitors";

// Light captures, 2x. Shoply where the words name Shoply data, Acme for dialogs Shoply has no capture of.
export const MONITORS_IMG = {
  list: {
    src: `${DIR}/monitors-list.webp`,
    width: 2880,
    height: 1800,
    alt: "Monitors of Shoply API: API Gateway over TCP, and Payments Provider, Shoply API, Status Page and Storefront over HTTP, each with its status, uptime, average latency and last run, Payments Provider down at 99.95%",
  },
  monitorPage: {
    src: `${DIR}/monitors-monitor-page.webp`,
    width: 2880,
    height: 1800,
    alt: "The Payments Provider monitor: down, 99.95% uptime, 127 ms average latency, a 1 minute interval and 2 recent incidents, with its availability bars, latency chart and a run history of down runs failing on body does not contain payments-provider-ok",
  },
  statusPage: {
    src: `${DIR}/monitors-status-page.webp`,
    width: 2880,
    height: 1800,
    alt: "The public Shoply Status page: all systems operational, and 90 days of daily uptime bars for Storefront, Shoply API, Payments Provider and Status Page",
  },
  newMonitorSheet: {
    src: `${DIR}/monitors-new-monitor-sheet.webp`,
    width: 1520,
    height: 1280,
    alt: "New Monitor sheet: an HTTP monitor run every minute with a 30 second timeout and 2 failures before down, a GET request with Headers, Auth and Body tabs, and expected results for status code 200, a 2000 ms maximum response time, body contains, body matches regex and at least 14 TLS days remaining",
  },
  recordIncident: {
    src: `${DIR}/monitors-record-incident.webp`,
    width: 1024,
    height: 1024,
    alt: "Record Incident dialog: an incident for an outage the monitors did not catch, which does not change any monitor's uptime numbers, with a title, a first update, and start and resolved times",
  },
  pastIncidents: {
    src: `${DIR}/monitors-past-incidents.webp`,
    width: 1664,
    height: 1510,
    alt: "Past Incidents on a public status page: Investigating, Identified, Monitoring and Resolved updates under each incident title",
  },
  incidentsCard: {
    src: `${DIR}/monitors-incidents-card.webp`,
    width: 1768,
    height: 524,
    alt: "A monitor's Incidents card: two resolved Card payments are failing at checkout incidents with their start and end times and the probe error, one with Write post-mortem and one with its Post-mortem",
  },
  postMortem: {
    src: `${DIR}/monitors-post-mortem.webp`,
    width: 2880,
    height: 1800,
    alt: "Post-mortem of the checkout coupon outage: its title, the linked incident and the tags checkout, coupon and panic, a Rich text and Markdown toggle, and the Summary, Impact and Timeline (UTC) sections",
  },
  oncallPage: {
    src: `${DIR}/monitors-oncall-page.webp`,
    width: 2880,
    height: 1800,
    alt: "On-call page [Shoply API] Check Payments Provider is down, opened by the rule Monitor down to page on-call, with the last error, a three-level escalation chain and its delivery timeline, acknowledged",
  },
} satisfies Record<string, Img>;

// Crops in the image's own pixels: the part of a window that proves the sentence beside it.
export const MONITORS_CROP = {
  detailTop: {
    img: MONITORS_IMG.monitorPage,
    rect: { x: 528, y: 28, w: 2320, h: 662 },
    alt: "Payments Provider monitor: down, 99.95% uptime, 127 ms average latency, 1 minute interval, 2 recent incidents and its availability bars",
  },
  runsErrors: {
    img: MONITORS_IMG.monitorPage,
    rect: { x: 1290, y: 1380, w: 1230, h: 330 },
    alt: "Run history of the Payments Provider monitor: each down run with its latency, status code 200 and the error body does not contain payments-provider-ok",
  },
  statusTop: {
    img: MONITORS_IMG.statusPage,
    rect: { x: 560, y: 80, w: 1760, h: 1430 },
    alt: "The public Shoply Status page: all systems operational, and 90 days of daily uptime bars for Storefront, Shoply API and Payments Provider, with 1 incident in the last 90 days",
  },
  pastTop: {
    img: MONITORS_IMG.pastIncidents,
    rect: { x: 0, y: 0, w: 1664, h: 1170 },
    alt: "Past Incidents on a public status page: Investigating, Identified, Monitoring and Resolved updates under Card payments are failing at checkout",
  },
  postMortemEditor: {
    img: MONITORS_IMG.postMortem,
    rect: { x: 528, y: 28, w: 2320, h: 1560 },
    alt: MONITORS_IMG.postMortem.alt,
  },
  pageSheet: {
    img: MONITORS_IMG.oncallPage,
    rect: { x: 1762, y: 0, w: 1118, h: 1290 },
    alt: MONITORS_IMG.oncallPage.alt,
  },
} satisfies Record<string, CropSpec>;

export const LIGHT_FRAME: CSSProperties = {
  border: "1px solid var(--hair)",
  boxShadow: "0 16px 48px rgba(15, 23, 42, 0.14)",
};

export const DARK_FRAME: CSSProperties = {
  border: "1px solid var(--hair-2)",
  boxShadow: "0 24px 80px rgba(0, 0, 0, 0.45)",
};

/** A two-tone heading: the grey start of the sentence, then its payoff in ink. */
export function MonitorsTitle({ t }: { t: Split }) {
  return (
    <>
      {t.grey} <em>{t.ink}</em>
    </>
  );
}

export function MonitorsHeroButtons({ className }: { className?: string }) {
  return (
    <div className={cn("hero-cta-row", className)}>
      {MONITORS_HERO.buttons.map((b) => (
        <Link key={b.label} href={b.href} className={b.primary ? "btn btn-accent" : "btn btn-ghost"}>
          {b.label}
          {b.primary ? <ArrowRight className="h-4 w-4" /> : null}
        </Link>
      ))}
    </div>
  );
}

/** A whole light capture on white (or on black with `dark`). */
export function Shot({
  img,
  className,
  dark = false,
  priority = false,
  alt,
}: {
  img: Img;
  className?: string;
  dark?: boolean;
  priority?: boolean;
  alt?: string;
}) {
  return (
    <div className={cn("overflow-hidden rounded-[12px] bg-white", className)} style={dark ? DARK_FRAME : LIGHT_FRAME}>
      <Image
        src={img.src}
        alt={alt ?? img.alt}
        width={img.width}
        height={img.height}
        sizes="(min-width: 1280px) 1024px, 100vw"
        priority={priority}
        fetchPriority={priority ? "high" : undefined}
        className="block h-auto w-full"
      />
    </div>
  );
}

/** A CSS crop: an aspect-ratio box with the image positioned inside, so only `rect` shows. */
export function Crop({
  crop,
  className,
  frame = "light",
  priority = false,
  style,
}: {
  crop: CropSpec;
  className?: string;
  frame?: "light" | "dark" | "none";
  priority?: boolean;
  style?: CSSProperties;
}) {
  const { img, rect } = crop;
  const frameStyle = frame === "light" ? LIGHT_FRAME : frame === "dark" ? DARK_FRAME : {};
  return (
    <div
      className={cn("relative overflow-hidden rounded-[12px] bg-white", className)}
      style={{ aspectRatio: `${rect.w} / ${rect.h}`, ...frameStyle, ...style }}
    >
      <Image
        src={img.src}
        alt={crop.alt}
        width={img.width}
        height={img.height}
        priority={priority}
        fetchPriority={priority ? "high" : undefined}
        className="absolute block h-auto max-w-none"
        style={{
          width: `${(img.width / rect.w) * 100}%`,
          left: `${(-rect.x / rect.w) * 100}%`,
          top: `${(-rect.y / rect.h) * 100}%`,
        }}
      />
    </div>
  );
}

/** A crop cut flush to the capture's text, framed with the capture's own background around it. */
export function PaddedCrop({
  crop,
  bg = "#f7f8fa",
  className,
}: {
  crop: CropSpec;
  bg?: string;
  className?: string;
}) {
  return (
    <div className={cn("rounded-[12px] p-4 sm:p-6", className)} style={{ background: bg, ...LIGHT_FRAME }}>
      <Crop crop={crop} frame="none" className="rounded-none" style={{ background: bg }} />
    </div>
  );
}

/** A dialog or sheet shown at its own size, centred in whatever tinted panel holds it. */
export function CenteredShot({
  img,
  max = 520,
  className,
  pad = "p-6 md:p-12",
}: {
  img: Img;
  max?: number;
  className?: string;
  pad?: string;
}) {
  return (
    <div className={cn("flex items-center justify-center", pad, className)}>
      <Image
        src={img.src}
        alt={img.alt}
        width={img.width}
        height={img.height}
        sizes={`(min-width: 768px) ${max}px, 100vw`}
        className="block h-auto w-full rounded-[10px]"
        style={{ maxWidth: max, border: "1px solid var(--hair)", boxShadow: "0 16px 48px rgba(0, 0, 0, 0.25)" }}
      />
    </div>
  );
}

export function MonitorsBullets({ items, className }: { items: string[]; className?: string }) {
  return (
    <ul className={cn("feat-bullets", className)}>
      {items.map((b) => (
        <li key={b}>{b}</li>
      ))}
    </ul>
  );
}

// The drawn spec: what "a full @playwright/test spec in the editor" looks like, syntax highlighted.
// No capture of the browser-check editor exists, so the section's own words are drawn instead.
type Tone = "kw" | "str" | "fn" | "tx" | "pn" | "env";
const TONES: Record<Tone, string> = {
  kw: "#9db4ff",
  str: "#7ee2b8",
  fn: "#f4f6fb",
  tx: "#c9d0dd",
  pn: "#8a93a6",
  env: "#ffd166",
};
const SPEC: [string, Tone][][] = [
  [["import", "kw"], [" { test, expect } ", "tx"], ["from", "kw"], [" ", "tx"], ["'@playwright/test'", "str"], [";", "pn"]],
  [],
  [["test", "fn"], ["(", "pn"], ["'checkout journey'", "str"], [", ", "pn"], ["async", "kw"], [" ({ page }) ", "tx"], ["=>", "kw"], [" {", "pn"]],
  [["  ", "tx"], ["await", "kw"], [" page.", "tx"], ["goto", "fn"], ["(process.env.", "tx"], ["SHOP_URL", "env"], [");", "pn"]],
  [["  ", "tx"], ["await", "kw"], [" page.", "tx"], ["getByRole", "fn"], ["(", "pn"], ["'button'", "str"], [", { name: ", "tx"], ["'Add to cart'", "str"], [" }).", "tx"], ["click", "fn"], ["();", "pn"]],
  [["  ", "tx"], ["await", "kw"], [" page.", "tx"], ["getByRole", "fn"], ["(", "pn"], ["'link'", "str"], [", { name: ", "tx"], ["'Checkout'", "str"], [" }).", "tx"], ["click", "fn"], ["();", "pn"]],
  [["  ", "tx"], ["await", "kw"], [" ", "tx"], ["expect", "fn"], ["(page.", "tx"], ["getByRole", "fn"], ["(", "pn"], ["'heading'", "str"], [", { name: ", "tx"], ["'Checkout'", "str"], [" }))", "tx"]],
  [["    .", "tx"], ["toBeVisible", "fn"], ["();", "pn"]],
  [["});", "pn"]],
];

export function PlaywrightSpec({ className, big = false }: { className?: string; big?: boolean }) {
  return (
    <div className={cn("term text-left", className)} style={{ boxShadow: "0 30px 80px -30px rgba(0,0,0,0.7)" }}>
      <div className="term-head">
        <span className="tdot" />
        <span className="tdot" />
        <span className="tdot" />
        <span className="ttl">@playwright/test</span>
      </div>
      <div
        className={cn(
          "overflow-x-auto px-4 py-4 font-mono leading-[1.75]",
          big ? "text-[12px] sm:text-[14px]" : "text-[11.5px] sm:text-[12.5px]",
        )}
      >
        <div className="min-w-max">
          {SPEC.map((line, i) => (
            <div key={i} className="grid grid-cols-[28px_1fr] whitespace-pre">
              <span className="select-none pr-3 text-right text-[10.5px]" style={{ color: "#5a6374" }}>
                {i + 1}
              </span>
              <span>
                {line.length === 0
                  ? " "
                  : line.map(([t, tone], j) => (
                      <span key={j} style={{ color: TONES[tone] }}>
                        {t}
                      </span>
                    ))}
              </span>
            </div>
          ))}
        </div>
      </div>
    </div>
  );
}
