import type { ReactNode } from "react";
import Image from "next/image";
import Link from "next/link";
import { ArrowRight } from "lucide-react";

import { cn } from "@/lib/utils";
import { Terminal } from "@/components/terminal";
import { FLEET_HERO, FLEET_TERMINAL, type FleetSection, type Img, type Split } from "@/components/fleet/fleet-content";

// Shared parts of /product/fleet: the light captures, the crops that show one part of them,
// the frames, the section row and the copy renderers. Every word comes from fleet-content.ts.

export type CropBox = { x: number; y: number; w: number; h: number };

export const FLEET_IMG = {
  serversWindow: {
    src: "/images/fleet/fleet-servers-window.webp",
    width: 2880,
    height: 1888,
    alt: "The servers of the organization Overview in Traceway: 1 of 7 servers needs attention above the health bar, and the nodes of the Kubernetes cluster shoply-production-eu with CPU, memory and disk rings",
  },
  servers: {
    src: "/images/fleet/fleet-servers-by-cluster.webp",
    width: 2880,
    height: 3484,
    alt: "The organization Overview: a card per project with its requests, success rate, errors and open alerts, then 1 of 7 servers needing attention, six healthy nodes grouped under the Kubernetes cluster shoply-production-eu and the host shop-backend, in a warning state, under Not in a Kubernetes cluster, each with CPU, memory and disk rings",
  },
  monitorsWindow: {
    src: "/images/fleet/fleet-monitors-window.webp",
    width: 2880,
    height: 1888,
    alt: "Organization Monitors: five monitors with their type, project, status, uptime, average latency and last run, Payments Provider down, and the incidents of the last 3 months below",
  },
  monitors: {
    src: "/images/fleet/fleet-monitors-incidents.webp",
    width: 2880,
    height: 2000,
    alt: "Organization Monitors: five monitors with their type, project, status, 30-day uptime and average latency, Payments Provider down at 99.90%, and the incidents of the last 3 months below",
  },
  switcher: {
    src: "/images/fleet/fleet-project-switcher.webp",
    width: 2880,
    height: 1888,
    alt: "The project picker open: the Overview of the Shoply organization first, then Shoply API, jQuery Frontend, Shoply Storefront, Traceway Monitoring, Flutter App, iOS App and Android App, and a New Project button",
  },
  issuesWindow: {
    src: "/images/fleet/fleet-issues-window.webp",
    width: 2880,
    height: 1888,
    alt: "Organization Issues: issues from Shoply API and Shoply Storefront in one list, each with its project, trend, event count and last seen time",
  },
  issues: {
    src: "/images/fleet/fleet-issues-last-24h.webp",
    width: 2880,
    height: 2000,
    alt: "Organization Issues over the last 30 minutes: issues from Shoply API and Shoply Storefront in one list, each with its project, trend, events and last seen time",
  },
} satisfies Record<string, Img>;

/** Pixel boxes (2x capture pixels) of the parts each section is about. */
export const CROP = {
  serversWide: { x: 528, y: 1626, w: 2320, h: 1830 },
  monitorsTable: { x: 528, y: 28, w: 2320, h: 992 },
  monitorsIncidents: { x: 528, y: 1028, w: 2320, h: 750 },
  issuesStrip: { x: 546, y: 398, w: 2284, h: 690 },
  issuesWide: { x: 528, y: 28, w: 2320, h: 1336 },
  switcherMenu: { x: 992, y: 226, w: 896, h: 1340 },
} satisfies Record<string, CropBox>;

export const CROP_ALT = {
  serversWide:
    "1 of 7 servers needs attention: six healthy shoply-eu nodes under the cluster shoply-production-eu, and shop-backend, in a warning state at 84% disk, under Not in a Kubernetes cluster",
  monitorsTable:
    "Organization Monitors: five monitors with type, project, status, uptime and average latency, Payments Provider down at 99.90%",
  monitorsIncidents:
    "Incidents of the last 3 months: Payments Provider is down, ongoing, an elevated checkout error rate, and an earlier resolved outage of the payments provider",
  issuesStrip: "Issues from Shoply API and Shoply Storefront in one list, each labelled with its project",
  issuesWide:
    "Organization Issues over the last 30 minutes: issues from Shoply API and Shoply Storefront, each with its project, trend, events and last seen time",
  switcherMenu:
    "The project picker open: the Overview of the Shoply organization first, its seven projects underneath",
} satisfies Record<keyof typeof CROP, string>;

/** One part of a capture, cut with CSS so the frame is the part's own edge. */
export function Crop({
  img,
  box,
  alt,
  priority,
  className,
}: {
  img: Img;
  box?: CropBox;
  alt?: string;
  priority?: boolean;
  className?: string;
}) {
  if (!box) {
    return (
      <Image
        src={img.src}
        alt={alt ?? img.alt}
        width={img.width}
        height={img.height}
        sizes="(min-width: 1280px) 1024px, 100vw"
        priority={priority}
        fetchPriority={priority ? "high" : undefined}
        className={cn("block h-auto w-full", className)}
      />
    );
  }
  return (
    <div className={cn("relative w-full overflow-hidden", className)} style={{ aspectRatio: `${box.w} / ${box.h}` }}>
      <Image
        src={img.src}
        alt={alt ?? img.alt}
        width={img.width}
        height={img.height}
        priority={priority}
        fetchPriority={priority ? "high" : undefined}
        className="absolute block"
        style={{
          width: `${(img.width / box.w) * 100}%`,
          maxWidth: "none",
          height: "auto",
          left: `${(-box.x / box.w) * 100}%`,
          top: `${(-box.y / box.h) * 100}%`,
        }}
      />
    </div>
  );
}

/** A light capture on white. */
export function Shot({
  img,
  box,
  alt,
  className,
}: {
  img: Img;
  box?: CropBox;
  alt?: string;
  className?: string;
}) {
  return (
    <div
      className={cn("overflow-hidden rounded-[12px] bg-white", className)}
      style={{ border: "1px solid var(--hair)", boxShadow: "0 16px 48px rgba(15, 23, 42, 0.14)" }}
    >
      <Crop img={img} box={box} alt={alt} />
    </div>
  );
}

/** A small partial centred in a tinted panel (`.feat-visual`). */
export function Partial({
  img,
  box,
  alt,
  max = 520,
}: {
  img: Img;
  box?: CropBox;
  alt?: string;
  max?: number;
}) {
  return (
    <div className="flex items-center justify-center p-5 sm:p-8 md:p-12">
      <div
        className="w-full overflow-hidden rounded-[10px] bg-white"
        style={{ maxWidth: max, border: "1px solid var(--hair)", boxShadow: "0 16px 48px rgba(0, 0, 0, 0.25)" }}
      >
        <Crop img={img} box={box} alt={alt} />
      </div>
    </div>
  );
}

/** A heading split once: the grey start, then the ink payoff. */
export function TwoTone({ t }: { t: Split }) {
  return (
    <>
      {t.grey} <em>{t.ink}</em>
    </>
  );
}

export function HeroButtons({ className }: { className?: string }) {
  return (
    <div className={cn("hero-cta-row", className)}>
      <Link href={FLEET_HERO.primary.href} className="btn btn-accent">
        {FLEET_HERO.primary.label} <ArrowRight className="h-4 w-4" />
      </Link>
      <Link href={FLEET_HERO.secondary.href} className="btn btn-ghost">
        {FLEET_HERO.secondary.label}
      </Link>
    </div>
  );
}

export function FleetTerminal({ className }: { className?: string }) {
  return (
    <Terminal
      className={cn("[&_.term-line>span]:[overflow-wrap:anywhere]", className)}
      title={FLEET_TERMINAL.title}
      lines={FLEET_TERMINAL.lines.map((l) => ({
        ln: l.ln,
        type: l.type,
        content: l.prompt ? (
          <>
            <span className="cmd">$</span> {l.text}
          </>
        ) : (
          l.text
        ),
      }))}
    />
  );
}

/**
 * The page's one collage: the monitors table at the back, the incident history in front,
 * and the Issues page as the strip that ties them.
 */
export function MonitorsCollage({ className }: { className?: string }) {
  return (
    <div className={className}>
      <div className="md:flex md:items-start">
        <div className="relative z-0 md:mt-20 md:w-[60%]">
          <Shot img={FLEET_IMG.monitors} box={CROP.monitorsTable} alt={CROP_ALT.monitorsTable} />
        </div>
        <div className="relative z-10 mt-5 md:-ml-[16%] md:mt-0 md:w-[56%]">
          <Shot img={FLEET_IMG.monitors} box={CROP.monitorsIncidents} alt={CROP_ALT.monitorsIncidents} />
        </div>
      </div>
      <div className="relative z-20 mt-5 md:mx-auto md:-mt-8 md:w-[78%]">
        <Shot img={FLEET_IMG.issues} box={CROP.issuesStrip} alt={CROP_ALT.issuesStrip} />
      </div>
    </div>
  );
}

/** A section of the white band: heading and paragraph, then the media with the bullets as a column beside it. */
export function FleetSectionRow({
  section,
  media,
  className = "py-12 md:py-14",
}: {
  section: FleetSection;
  media: ReactNode;
  className?: string;
}) {
  return (
    <section className={className}>
      <div className="wrap">
        <h2 className="max-w-[24ch]" style={{ fontSize: "clamp(28px, 2.8vw, 40px)" }}>
          <TwoTone t={section.title} />
        </h2>
        <p className="mt-4 max-w-[640px] text-[16px] leading-[1.65] text-fg-1">{section.body}</p>
        <div className="mt-10 grid gap-8 md:grid-cols-[7fr_3fr] md:gap-12">
          <div className="min-w-0">{media}</div>
          <ul className="self-start border-t border-hair">
            {section.bullets.map((b) => (
              <li key={b} className="border-b border-hair py-4 text-[15px] font-medium leading-snug text-fg-0">
                {b}
              </li>
            ))}
          </ul>
        </div>
      </div>
    </section>
  );
}
