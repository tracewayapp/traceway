import Image from "next/image";
import Link from "next/link";
import { Fragment, type CSSProperties, type ReactNode } from "react";
import { ArrowRight } from "lucide-react";

import type { FaqItem } from "@/components/faq-list";
import type { FaqEntry } from "@/components/faq-structured-data";
import { cn } from "@/lib/utils";
import {
  ON_CALL_FAQ,
  ON_CALL_HERO,
  type Answer,
  type OnCallSection,
  type Shot,
  type Split,
} from "@/components/on-call/on-call-content";

// ---------------------------------------------------------------------------------------------
// Light captures (public/images/on-call, 2x). A crop is a rectangle of the source image in its
// own pixels, shown through an aspect-ratio box (see Crop).
// ---------------------------------------------------------------------------------------------

export type CropSpec = Shot & { x: number; y: number; w: number; h: number };

export const WINDOW_SCHEDULE: Shot = {
  src: "/images/on-call/on-call-schedule-week.webp",
  alt: "On-Call schedules in the Shoply API project: the Shoply Primary On-Call week with its Daytime and Overnight layers and the Schedule row they produce",
  width: 2880,
  height: 1800,
};

const PAGE = { src: "/images/on-call/on-call-page-detail.webp", width: 2880, height: 1800 };
const ALERTS = { src: "/images/on-call/on-call-alert-rules.webp", width: 2880, height: 1800 };

export const SCHEDULE_PART: CropSpec = {
  src: WINDOW_SCHEDULE.src,
  width: WINDOW_SCHEDULE.width,
  height: WINDOW_SCHEDULE.height,
  alt: "Shoply Primary On-Call from Monday to Thursday: the Daytime and Overnight layers and the Schedule row that stacking them produces",
  x: 546,
  y: 562,
  w: 1440,
  h: 620,
};

export const CHAIN: CropSpec = {
  ...PAGE,
  alt: "A page's escalation chain: Shoply Primary On-Call, Shoply Secondary On-Call after five minutes, Maya Torres after ten more, repeated twice",
  x: 1790,
  y: 700,
  w: 1050,
  h: 320,
};

export const SHEET: CropSpec = {
  ...PAGE,
  alt: "An acknowledged page: its rule and event count, the escalation chain at L1, and the delivery timeline with the email to priya.raman@shoply.example sent and Grace Kim's acknowledgement",
  x: 1760,
  y: 0,
  w: 1120,
  h: 1280,
};

export const NOTIFICATION_RULES: CropSpec = {
  src: "/images/on-call/on-call-notification-rules.webp",
  width: 2600,
  height: 1600,
  alt: "Notification rules: high urgency notifies Slack at once and email after five minutes, low urgency notifies Slack at once",
  x: 528,
  y: 200,
  w: 1040,
  h: 680,
};

export const CONTACT_NOTE: CropSpec = {
  src: "/images/on-call/on-call-contact-methods.webp",
  width: 2600,
  height: 1600,
  alt: "When you're paged, Traceway notifies every enabled method. With none configured, your account email is used.",
  x: 544,
  y: 150,
  w: 1640,
  h: 96,
};

export const RULES_TABLE: CropSpec = {
  ...ALERTS,
  alt: "Alert rules with their type and channel: Error rate > 5%, GET /api/products p95 > 2s and Monitor down open a page through the Page Shoply On-Call channel, and three more rules notify Engineering email and #shoply-alerts",
  x: 546,
  y: 278,
  w: 1510,
  h: 715,
};

export const TEST_DIALOG: Shot = {
  src: "/images/on-call/on-call-test-channel-dialog.webp",
  alt: "Test Channel: testing Platform pager opens a real page and notifies whoever is on call, exactly as a firing rule would",
  width: 1024,
  height: 396,
};

// The dark acknowledge capture, cut to its card (the rest is empty dark margin).
export const ACK_CARD: CropSpec = {
  src: "/images/oncall-ack-link.png",
  width: 1440,
  height: 1120,
  alt: "The no-login acknowledge page: Check \"Payments Provider\" is down, acknowledged by Grace Kim",
  x: 220,
  y: 120,
  w: 1000,
  h: 880,
};

// ---------------------------------------------------------------------------------------------
// Copy
// ---------------------------------------------------------------------------------------------

export function Title({ t }: { t: Split }) {
  return (
    <>
      {t.grey} <em>{t.ink}</em>
      {t.after ?? null}
    </>
  );
}

export function HeroButtons({ className }: { className?: string }) {
  const { primary, secondary } = ON_CALL_HERO;
  return (
    <div className={cn("hero-cta-row", className)}>
      <Link href={primary.href} className="btn btn-accent">
        {primary.label} <ArrowRight className="h-4 w-4" />
      </Link>
      <Link href={secondary.href} className="btn btn-ghost">
        {secondary.label}
      </Link>
    </div>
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

// Heading, paragraph and bullets of one section.
export function SectionCopy({
  s,
  className,
  size = "row",
}: {
  s: OnCallSection;
  className?: string;
  size?: "row" | "small";
}) {
  return (
    <div className={className}>
      <h2 style={size === "small" ? { fontSize: "clamp(26px, 2.6vw, 38px)" } : undefined}>
        <Title t={s.title} />
      </h2>
      <p className="mt-5 max-w-[480px] text-[17px] text-fg-1">{s.description}</p>
      <Bullets items={s.bullets} />
    </div>
  );
}

// Copy in 5 columns, media in 7, media on the left when `mediaFirst` (copy first on phones).
export function SplitRow({
  s,
  mediaFirst,
  children,
  className,
}: {
  s: OnCallSection;
  mediaFirst?: boolean;
  children: ReactNode;
  className?: string;
}) {
  return (
    <section id={s.id} className={cn("wrap scroll-mt-24 py-16 md:py-24", className)}>
      <div
        className={cn(
          "grid items-center gap-10 lg:gap-16",
          mediaFirst ? "lg:grid-cols-[minmax(0,7fr)_minmax(0,5fr)]" : "lg:grid-cols-[minmax(0,5fr)_minmax(0,7fr)]",
        )}
      >
        <div className={cn("min-w-0", mediaFirst && "lg:order-2")}>
          <SectionCopy s={s} />
        </div>
        <div className={cn("min-w-0", mediaFirst && "lg:order-1")}>{children}</div>
      </div>
    </section>
  );
}

// ---------------------------------------------------------------------------------------------
// Frames
// ---------------------------------------------------------------------------------------------

const LIGHT_FRAME: CSSProperties = {
  border: "1px solid var(--hair)",
  boxShadow: "0 16px 48px rgba(15, 23, 42, 0.14)",
};

const PARTIAL_FRAME: CSSProperties = {
  border: "1px solid var(--hair)",
  boxShadow: "0 16px 48px rgba(0, 0, 0, 0.18)",
};

// A capture on the black hero.
export function HeroShot({ img, className, priority }: { img: Shot; className?: string; priority?: boolean }) {
  return (
    <Image
      src={img.src}
      alt={img.alt}
      width={img.width}
      height={img.height}
      priority={priority}
      fetchPriority={priority ? "high" : undefined}
      className={cn("block h-auto w-full rounded-[12px]", className)}
      style={{ border: "1px solid var(--hair-2)", boxShadow: "0 24px 80px rgba(0, 0, 0, 0.45)" }}
    />
  );
}

// Part of a capture: an aspect-ratio box with the full image positioned inside it.
export function Crop({
  c,
  className,
  frame = "partial",
  style,
}: {
  c: CropSpec;
  className?: string;
  frame?: "partial" | "light" | "none";
  style?: CSSProperties;
}) {
  const frameStyle = frame === "partial" ? PARTIAL_FRAME : frame === "light" ? LIGHT_FRAME : undefined;
  return (
    <div
      className={cn("relative overflow-hidden", frame !== "none" && "rounded-[10px] bg-white", className)}
      style={{ aspectRatio: `${c.w} / ${c.h}`, ...frameStyle, ...style }}
    >
      <Image
        src={c.src}
        alt={c.alt}
        width={c.width}
        height={c.height}
        className="absolute block max-w-none"
        style={{
          width: `${(c.width / c.w) * 100}%`,
          height: "auto",
          left: `${(-c.x / c.w) * 100}%`,
          top: `${(-c.y / c.h) * 100}%`,
        }}
      />
    </div>
  );
}

// A whole light partial (dialog) with the partial frame.
export function Partial({ img, className }: { img: Shot; className?: string }) {
  return (
    <Image
      src={img.src}
      alt={img.alt}
      width={img.width}
      height={img.height}
      className={cn("block h-auto w-full rounded-[10px]", className)}
      style={PARTIAL_FRAME}
    />
  );
}

// The tinted panel of FeatureRow (.feat-visual), with a partial centred in it.
export function Tint({ children, className }: { children: ReactNode; className?: string }) {
  return (
    <div className={cn("feat-visual flex flex-col items-center justify-center gap-5 p-6 sm:p-10", className)}>
      {children}
    </div>
  );
}

// A pinned-black panel for the dark captures inside the white band.
export function DarkPanel({ children, className }: { children: ReactNode; className?: string }) {
  return (
    <div
      className={cn("dark-tile overflow-hidden rounded-[14px] p-3 sm:p-5", className)}
      style={{ background: "#05070c" }}
    >
      {children}
    </div>
  );
}

export function DarkShot({ img, className }: { img: Shot; className?: string }) {
  return (
    <Image
      src={img.src}
      alt={img.alt}
      width={img.width}
      height={img.height}
      className={cn("mx-auto block h-auto w-full rounded-[10px]", className)}
    />
  );
}

// ---------------------------------------------------------------------------------------------
// The one collage of the page: two overlapping partials and a strip.
// ---------------------------------------------------------------------------------------------

export function Collage({
  back,
  front,
  strip,
  className,
}: {
  back: CropSpec;
  front: CropSpec;
  strip?: CropSpec;
  className?: string;
}) {
  return (
    <div className={className}>
      <div className="md:flex md:items-start">
        <div className="relative z-0 md:mt-20 md:w-[56%]">
          <Crop c={back} frame="light" />
        </div>
        <div className="relative z-10 mt-5 md:-ml-[12%] md:mt-0 md:w-[56%]">
          <Crop c={front} frame="light" />
        </div>
      </div>
      {strip ? (
        // A wide strip only reads at desktop width; under md the two partials carry the point.
        <div className="relative z-20 mt-5 hidden md:mx-auto md:-mt-8 md:block md:w-[88%]">
          <Crop c={strip} frame="light" />
        </div>
      ) : null}
    </div>
  );
}

// ---------------------------------------------------------------------------------------------
// FAQ answers: rendered with <code> on the page, flattened to plain text for structured data.
// ---------------------------------------------------------------------------------------------

function answerNode(a: Answer): ReactNode {
  if (typeof a === "string") return a;
  return (
    <p>
      {a.map((seg, i) =>
        typeof seg === "string" ? <Fragment key={i}>{seg}</Fragment> : <code key={i}>{seg.code}</code>,
      )}
    </p>
  );
}

function answerText(a: Answer): string {
  if (typeof a === "string") return a;
  return a.map((seg) => (typeof seg === "string" ? seg : seg.code)).join("");
}

export const FAQ_ITEMS: FaqItem[] = ON_CALL_FAQ.map((f) => ({ q: f.q, a: answerNode(f.a) }));

export const FAQ_TEXT: FaqEntry[] = ON_CALL_FAQ.map((f) => ({ q: f.q, a: answerText(f.a) }));
