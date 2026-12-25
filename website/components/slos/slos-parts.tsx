import Image from "next/image";
import Link from "next/link";
import { ArrowRight } from "lucide-react";
import type { CSSProperties, ReactNode } from "react";

import { SLOS_HERO, type SlosSection, type Split } from "@/components/slos/slos-content";
import { cn } from "@/lib/utils";

// Shared parts of /product/slos: the light captures with alt texts that say what each one shows, the
// frames they sit in, and the split layout four of the sections use.

/* ------------------------------------------------------------------ captures */

type ShotDef = { src: string; width: number; height: number; alt: string };

export const SLOS_SHOTS = {
  storefrontObjectives: {
    src: "/images/slos/slos-storefront-objectives.webp",
    width: 3120,
    height: 2046,
    alt: "The Shoply Storefront SLOs page: crash-free sessions for all versions and for release 0.2.0, and interaction, INP, LCP and route change objectives, each with its target, window, current SLI, budget left and burn rate",
  },
  checkoutApiObjectives: {
    src: "/images/slos/slos-checkout-api-objectives.webp",
    width: 3000,
    height: 1080,
    alt: "The SLOs list of checkout-api: Checkout availability, an endpoint objective at 85.53% against 99.9%, and Storefront availability, a monitor objective at 100.00%",
  },
  newSloForm: {
    src: "/images/slos/slos-new-slo-form.webp",
    width: 1520,
    height: 1400,
    alt: "The New SLO form: an Endpoint indicator on POST /api/checkout, good when the status is below 500, a 99.9% target over 30 days and a Preview last 24h button",
  },
  burnRateRule: {
    src: "/images/slos/slos-burn-rate-rule.webp",
    width: 1024,
    height: 2040,
    alt: "A new SLO Burn Rate rule for Checkout availability on the Platform pager channel, with the Fast 14.4x 1h/5m, Slow 6x 6h/30m and Long 1x 3d/6h presets and a 60 and 5 minute window",
  },
  alertRules: {
    src: "/images/slos/slos-alert-rules.webp",
    width: 1768,
    height: 454,
    alt: "The alert rules of an SLO: Checkout availability is burning fast, an SLO Burn Rate rule at 14.4x over 60m/5m to Platform pager, and Checkout availability used 80% of its budget, an SLO Budget Consumed rule to #checkout-alerts",
  },
  storefrontAvailability: {
    src: "/images/slos/slos-storefront-availability.webp",
    width: 1768,
    height: 2018,
    alt: "The Storefront availability SLO page: current SLI 100.00% against a 99.9% target over 30 days, the error budget left, burn rates over 1 hour and 6 hours, and the SLI and error budget charts with the target and budget exhausted lines",
  },
  checkoutBreached: {
    src: "/images/slos/slos-checkout-breached.webp",
    width: 2720,
    height: 1800,
    alt: "The Checkout availability SLO page, breached: current SLI 85.53% against a 99.9% target over 30 days, an error budget overspent at -14,369%, burn rate tiles and the SLI chart under its target line",
  },
} satisfies Record<string, ShotDef>;

export type ShotKey = keyof typeof SLOS_SHOTS;

/** A crop is a rectangle of a capture in image pixels: [x, y, width, height]. */
type CropDef = { shot: ShotKey; rect: [number, number, number, number]; alt: string };

export const SLOS_CROPS = {
  metricRows: {
    shot: "storefrontObjectives",
    rect: [546, 1098, 1471, 437],
    alt: "Three frontend objectives of the Shoply Storefront: INP under 200 ms, LCP under 2.5 s and route changes under 1 s, each a metric objective over 7 days",
  },
  sessionRows: {
    shot: "storefrontObjectives",
    rect: [546, 434, 1471, 372],
    alt: "Two crash-free session objectives of the Shoply Storefront: one across all versions and one for release 0.2.0 that is rolling out, both at 99% over 7 days",
  },
  storefrontTable: {
    shot: "storefrontObjectives",
    rect: [546, 434, 2524, 1101],
    alt: "Every objective of the Shoply Storefront: two crash-free session objectives and five metric objectives on interactions, INP, LCP and route changes, with their current SLI, budget left and burn rate",
  },
  checkoutApiRows: {
    shot: "checkoutApiObjectives",
    rect: [546, 434, 1290, 371],
    alt: "Two objectives of checkout-api: Checkout availability on an endpoint and Storefront availability on a monitor, both at 99.9% over 30 days",
  },
  checkoutApiRowsWide: {
    shot: "checkoutApiObjectives",
    rect: [546, 434, 2404, 371],
    alt: "Two objectives of checkout-api: Checkout availability on an endpoint at 85.53% with its budget overspent, and Storefront availability on a monitor at 100.00%",
  },
  ruleTop: {
    shot: "burnRateRule",
    rect: [0, 0, 1024, 1100],
    alt: "A new rule named Checkout availability is burning fast, on the Platform pager channel, of type SLO Burn Rate, which also sends a recovery notice once the burn slows down",
  },
  rulePresets: {
    shot: "burnRateRule",
    rect: [60, 1100, 700, 210],
    alt: "The burn rate presets: Fast 14.4x 1h/5m, Slow 6x 6h/30m and Long 1x 3d/6h",
  },
  storefrontCharts: {
    shot: "storefrontAvailability",
    rect: [0, 0, 1768, 1715],
    alt: SLOS_SHOTS.storefrontAvailability.alt,
  },
  checkoutBreachedTop: {
    shot: "checkoutBreached",
    rect: [540, 28, 2136, 1084],
    alt: "The Checkout availability SLO, breached: 85.53% against a 99.9% target, an error budget overspent at -14,369%, and the SLI under its target line",
  },
  checkoutBreachedTiles: {
    shot: "checkoutBreached",
    rect: [545, 265, 1064, 238],
    alt: "A breached objective: current SLI 85.53% against a 99.9% target over 30 days, and an error budget left of -14,369%, overspent",
  },
} satisfies Record<string, CropDef>;

export type CropKey = keyof typeof SLOS_CROPS;

/* -------------------------------------------------------------------- frames */

type Frame = "light" | "partial" | "hero";

const LIGHT_FRAME: CSSProperties = {
  border: "1px solid var(--hair)",
  boxShadow: "0 16px 48px rgba(15, 23, 42, 0.14)",
};

const PARTIAL_FRAME: CSSProperties = {
  border: "1px solid var(--hair)",
  boxShadow: "0 16px 48px rgba(0, 0, 0, 0.25)",
};

const HERO_FRAME: CSSProperties = {
  border: "1px solid var(--hair-2)",
  boxShadow: "0 24px 80px rgba(0, 0, 0, 0.45)",
};

function frameOf(frame: Frame): { className: string; style: CSSProperties } {
  if (frame === "partial") return { className: "rounded-[10px] bg-white", style: PARTIAL_FRAME };
  if (frame === "hero") return { className: "rounded-[12px] bg-white", style: HERO_FRAME };
  return { className: "rounded-[12px] bg-white", style: LIGHT_FRAME };
}

/**
 * One crop of a capture, cut with CSS: an aspect-ratio box with overflow hidden and the whole image
 * positioned inside it. `phone` swaps in a narrower crop under md, so no strip gets wider than 4:1 there.
 */
export function Crop({
  crop,
  phone,
  frame = "light",
  className,
}: {
  crop: CropKey;
  phone?: CropKey;
  frame?: Frame;
  className?: string;
}) {
  if (phone) {
    return (
      <>
        <CropBox crop={phone} frame={frame} className={cn("md:hidden", className)} />
        <CropBox crop={crop} frame={frame} className={cn("hidden md:block", className)} />
      </>
    );
  }
  return <CropBox crop={crop} frame={frame} className={className} />;
}

function CropBox({ crop, frame, className }: { crop: CropKey; frame: Frame; className?: string }) {
  const def: CropDef = SLOS_CROPS[crop];
  const shot: ShotDef = SLOS_SHOTS[def.shot];
  const [x, y, w, h] = def.rect;
  const f = frameOf(frame);
  return (
    <div
      className={cn("relative overflow-hidden", f.className, className)}
      style={{ aspectRatio: `${w} / ${h}`, ...f.style }}
    >
      <Image
        src={shot.src}
        alt={def.alt}
        width={shot.width}
        height={shot.height}
        className="absolute block h-auto"
        style={{
          width: `${(shot.width / w) * 100}%`,
          maxWidth: "none",
          left: `${(-x / w) * 100}%`,
          top: `${(-y / h) * 100}%`,
        }}
      />
    </div>
  );
}

/** A whole capture in a frame. */
export function Shot({
  shot,
  frame = "light",
  className,
  priority,
  sizes,
}: {
  shot: ShotKey;
  frame?: Frame;
  className?: string;
  priority?: boolean;
  sizes?: string;
}) {
  const s: ShotDef = SLOS_SHOTS[shot];
  const f = frameOf(frame);
  return (
    <div className={cn("overflow-hidden", f.className, className)} style={f.style}>
      <Image src={s.src} alt={s.alt} width={s.width} height={s.height} sizes={sizes ?? "(min-width: 1024px) 58vw, 100vw"} priority={priority} fetchPriority={priority ? "high" : undefined} className="block h-auto w-full" />
    </div>
  );
}

/** A small partial centred in a tinted .feat-visual panel. */
export function Panel({ children, className }: { children: ReactNode; className?: string }) {
  return (
    <div className={cn("feat-visual flex flex-col items-center justify-center gap-5 p-5 sm:p-8 md:p-10", className)}>
      {children}
    </div>
  );
}

/**
 * The page's one collage, carried by the alert section: the SLO Burn Rate rule on Platform pager at the
 * back, the SLO's two alert rules in front, and the three presets tying them together. Under md the three
 * stack in that order.
 */
export function AlertCollage() {
  return (
    <div className="md:flex md:items-start">
      <div className="relative z-0 mx-auto w-full max-w-[420px] md:mx-0 md:w-[46%] md:max-w-none">
        <Crop crop="ruleTop" />
      </div>
      <div className="relative z-10 mt-5 md:mt-28 md:-ml-[10%] md:w-[64%]">
        <Shot shot="alertRules" />
        <div className="relative z-20 mt-5 max-w-[360px] md:-ml-[18%] md:mt-6 md:w-[58%] md:max-w-none">
          <Crop crop="rulePresets" />
        </div>
      </div>
    </div>
  );
}

/* --------------------------------------------------------------------- words */

/** A two-tone heading from a { grey, ink } split: the grey start of the sentence, the ink payoff. */
export function Two({ t }: { t: Split }) {
  return (
    <>
      {t.grey} <em>{t.ink}</em>
    </>
  );
}

export function Bullets({ items, className }: { items: string[]; className?: string }) {
  return (
    <ul className={cn("feat-bullets", className)}>
      {items.map((b) => (
        <li key={b}>{b}</li>
      ))}
    </ul>
  );
}

function SectionCta({ section }: { section: SlosSection }) {
  if (!section.cta) return null;
  return (
    <div className="mt-6">
      <Link href={section.cta.href} className="btn btn-ghost">
        {section.cta.label} <ArrowRight className="h-4 w-4" aria-hidden />
      </Link>
    </div>
  );
}

function SectionNote({ section }: { section: SlosSection }) {
  if (!section.note) return null;
  return <p className="mt-6 text-sm text-muted-foreground">{section.note}</p>;
}

/**
 * A section's words on one side and its partial in a tinted panel on the other. `flip` puts the visual on
 * the left.
 */
export function SlosSplit({ section, flip, children }: { section: SlosSection; flip?: boolean; children: ReactNode }) {
  return (
    <section id={section.id} className="py-16 md:py-24">
      <div
        className={cn(
          "wrap grid items-center gap-10 md:gap-14",
          flip ? "lg:grid-cols-[minmax(0,7fr)_minmax(0,5fr)]" : "lg:grid-cols-[minmax(0,5fr)_minmax(0,7fr)]",
        )}
      >
        <div className={cn("min-w-0", flip && "lg:order-2")}>
          <h2>
            <Two t={section.title} />
          </h2>
          <p className="mt-5 max-w-[520px] text-[16px] text-pretty">{section.description}</p>
          <Bullets items={section.bullets} className="max-w-[520px]" />
          <SectionCta section={section} />
          <SectionNote section={section} />
        </div>
        <div className={cn("min-w-0", flip && "lg:order-1")}>{children}</div>
      </div>
    </section>
  );
}

/* ---------------------------------------------------------------- hero bits */

export function HeroButtons({ className }: { className?: string }) {
  return (
    <div className={cn("hero-cta-row", className)}>
      <Link href={SLOS_HERO.primary.href} className="btn btn-accent">
        {SLOS_HERO.primary.label} <ArrowRight className="h-4 w-4" aria-hidden />
      </Link>
      <Link href={SLOS_HERO.secondary.href} className="btn btn-ghost">
        {SLOS_HERO.secondary.label}
      </Link>
    </div>
  );
}
