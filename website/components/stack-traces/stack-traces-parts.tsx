import Image from "next/image";
import Link from "next/link";
import { ArrowRight } from "lucide-react";
import type { CSSProperties } from "react";

import { STACK_HERO, type Split } from "@/components/stack-traces/stack-traces-content";

export type Img = { src: string; alt: string; width: number; height: number };
export type Box = { x: number; y: number; w: number; h: number };
export type CropSpec = Img & { box: Box };

// Light dashboard captures, at their real pixel size. Alt texts say what each one shows.
export const STACK_IMG = {
  storefrontIssues: {
    src: "/images/stack-traces/stack-traces-storefront-issues.webp",
    alt: "Issues of the Shoply Storefront project: two TypeErrors and three failed requests, each with its trend, event count and last seen time",
    width: 2880,
    height: 1800,
  },
  orgIssues: {
    src: "/images/stack-traces/stack-traces-organization-issues.webp",
    alt: "Shoply organization Issues over the last 30 minutes: Go errors from Shoply API and failed requests and TypeErrors from Shoply Storefront, each with its project, trend, event count and last seen time",
    width: 2880,
    height: 2000,
  },
  issueDetail: {
    src: "/images/stack-traces/stack-traces-issue-detail.webp",
    alt: "The issue TypeError: Cannot read properties of null (reading 'percent') with its exception hash, its stack trace mapped to CheckoutPage.jsx and its session",
    width: 2880,
    height: 1800,
  },
  everyPlatform: {
    src: "/images/stack-traces/stack-traces-every-platform.webp",
    alt: "Organization issues: a browser TypeError, an Android ANR, a native crash and a Kotlin exception, an iOS app hang and a watchdog termination",
    width: 2764,
    height: 908,
  },
  replay: {
    src: "/images/stack-traces/stack-traces-session-replay.webp",
    alt: "Session replay of the Northwind checkout at the moment Pay was clicked, the typed email and card number masked",
    width: 2124,
    height: 1224,
  },
  context: {
    src: "/images/stack-traces/stack-traces-session-context.webp",
    alt: "Session context of the same visit: the ERROR log payment failed: card_declined (order 10482) at 7.5 seconds, and 10 actions",
    width: 2124,
    height: 466,
  },
  android: {
    src: "/images/stack-traces/stack-traces-android-deobfuscated.webp",
    alt: "Android stack trace deobfuscated with an R8 mapping: CardTokenizer.kt line 33, PaymentSheet.kt line 93, CheckoutActivity.kt line 149",
    width: 1564,
    height: 684,
  },
} satisfies Record<string, Img>;

// CSS crops of the light windows, cut to the part that proves the section.
export const STACK_CROP = {
  // The storefront's issue list without the empty space under it.
  storefrontTop: { ...STACK_IMG.storefrontIssues, box: { x: 0, y: 0, w: 2880, h: 1300 } },
  // The organization issue table: Shoply API (Go) and Shoply Storefront (browser) rows mixed.
  orgTable: {
    ...STACK_IMG.orgIssues,
    alt: "Organization issues: Go errors from Shoply API and failed requests from Shoply Storefront in one list, each with its project, trend and event count",
    box: { x: 546, y: 466, w: 2284, h: 966 },
  },
  // The issue page down to its stack trace card: title, exception hash, occurrences, mapped frame.
  grouping: {
    ...STACK_IMG.issueDetail,
    alt: "TypeError: Cannot read properties of null (reading 'percent') with its exception hash d5c93f70f2660051, 139 occurrences and its frame in CheckoutPage.jsx at line 10:40",
    box: { x: 528, y: 28, w: 2320, h: 800 },
  },
} satisfies Record<string, CropSpec>;

export const FRAME_LIGHT: CSSProperties = {
  border: "1px solid var(--hair)",
  boxShadow: "0 16px 48px rgba(15, 23, 42, 0.14)",
};
export const FRAME_HERO: CSSProperties = {
  border: "1px solid var(--hair-2)",
  boxShadow: "0 24px 80px rgba(0, 0, 0, 0.45)",
};
export const FRAME_PARTIAL: CSSProperties = {
  border: "1px solid var(--hair)",
  boxShadow: "0 16px 48px rgba(0, 0, 0, 0.25)",
};

/** A two-tone heading's content: the grey start of the sentence, then the <em> payoff. */
export function TwoTone({ t }: { t: Split }) {
  return (
    <>
      {t.grey}
      <em>{t.ink}</em>
    </>
  );
}

/** An image cut to `box` (natural pixels): an aspect-ratio box with the image positioned inside. */
export function Crop({
  src,
  alt,
  width,
  height,
  box,
  className = "",
  style,
  priority = false,
}: CropSpec & { className?: string; style?: CSSProperties; priority?: boolean }) {
  return (
    <div className={`relative overflow-hidden ${className}`} style={{ aspectRatio: `${box.w} / ${box.h}`, ...style }}>
      <Image
        src={src}
        alt={alt}
        width={width}
        height={height}
        priority={priority}
        fetchPriority={priority ? "high" : undefined}
        className="absolute block h-auto"
        style={{
          width: `${(width / box.w) * 100}%`,
          maxWidth: "none",
          left: `${(-box.x / box.w) * 100}%`,
          top: `${(-box.y / box.h) * 100}%`,
        }}
      />
    </div>
  );
}

/** A light capture on white: 12px radius, hairline, soft shadow. */
export function Shot({ img, className = "", priority = false }: { img: Img; className?: string; priority?: boolean }) {
  return (
    <div className={`overflow-hidden rounded-[12px] bg-white ${className}`} style={FRAME_LIGHT}>
      <Image
        src={img.src}
        alt={img.alt}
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

/** A cropped light capture in the same frame as Shot. */
export function CropShot({ crop, className = "", frame = FRAME_LIGHT }: { crop: CropSpec; className?: string; frame?: CSSProperties }) {
  return <Crop {...crop} className={`rounded-[12px] bg-white ${className}`} style={frame} />;
}

/** A partial image with the frame the logs page gives partials inside a tinted panel. */
export function Partial({ img, max = 600, className = "" }: { img: Img; max?: number; className?: string }) {
  return (
    <Image
      src={img.src}
      alt={img.alt}
      width={img.width}
      height={img.height}
      sizes={`(min-width: 768px) ${max}px, 100vw`}
      className={`mx-auto block h-auto w-full rounded-[10px] ${className}`}
      style={{ maxWidth: max, ...FRAME_PARTIAL }}
    />
  );
}

/** The two hero buttons: the issues docs and the Cloud sign-up. */
export function HeroButtons({ className = "" }: { className?: string }) {
  return (
    <div className={`hero-cta-row ${className}`}>
      <Link href={STACK_HERO.primary.href} className="btn btn-accent">
        {STACK_HERO.primary.label} <ArrowRight className="h-4 w-4" aria-hidden />
      </Link>
      <Link href={STACK_HERO.secondary.href} className="btn btn-ghost">
        {STACK_HERO.secondary.label}
      </Link>
    </div>
  );
}

/** The Replaces line under the hero buttons. */
export function Replaces({ className = "" }: { className?: string }) {
  return <p className={`mt-6 font-mono text-[12px] text-fg-3 ${className}`}>{STACK_HERO.replaces}</p>;
}

/** A text link with an arrow, in the link colour of the band it sits in. */
export function TextLink({ href, label, className = "" }: { href: string; label: string; className?: string }) {
  return (
    <Link
      href={href}
      className={`inline-flex items-center gap-2 text-sm font-medium text-a2 underline-offset-4 hover:underline ${className}`}
    >
      {label} <ArrowRight className="h-4 w-4" aria-hidden />
    </Link>
  );
}
