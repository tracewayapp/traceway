import Image from "next/image";
import { ArrowRight } from "lucide-react";

type Logo = { src: string; w: number; h: number; alt: string };
type Row = { stack: string; logos: Logo[]; template: string; tone: string };

const OTEL: Logo = { src: "/images/frameworks/otel.png", w: 250, h: 250, alt: "OpenTelemetry" };
const REACT: Logo = { src: "/images/frameworks/react.png", w: 45, h: 40, alt: "React" };
const SVELTE: Logo = { src: "/images/frameworks/svelte.png", w: 45, h: 45, alt: "Svelte" };
const FLUTTER: Logo = { src: "/images/frameworks/flutter.png", w: 52, h: 64, alt: "Flutter" };
const ANDROID: Logo = { src: "/images/frameworks/android.png", w: 45, h: 36, alt: "Android" };
const SWIFT: Logo = { src: "/images/frameworks/swift.png", w: 200, h: 171, alt: "iOS" };

// The default per project type, from the dashboards docs.
const ROWS: Row[] = [
  { stack: "OpenTelemetry backend", logos: [OTEL], template: "OTelemetry Server Agent", tone: "#eb6834" },
  { stack: "React, Vue, Svelte, jQuery", logos: [REACT, SVELTE], template: "Web Performance", tone: "#2a78d6" },
  { stack: "Flutter app", logos: [FLUTTER], template: "Flutter Performance", tone: "#149eca" },
  { stack: "React Native app", logos: [REACT], template: "React Native Performance", tone: "#e87ba4" },
  { stack: "Android or iOS app", logos: [ANDROID, SWIFT], template: "Mobile Performance", tone: "#1baf7a" },
];

// Which dashboard a new project opens on, by the stack it runs.
export function StackDefaults() {
  return (
    <section className="py-20 md:py-24">
      <div className="wrap grid items-center gap-12 lg:grid-cols-[minmax(0,4fr)_minmax(0,7fr)] lg:gap-16">
        <h2 className="max-w-[16ch]">
          A new project opens <em>with the dashboard that fits its stack.</em>
        </h2>
        <ul className="grid gap-2.5">
          {ROWS.map((r) => (
            <li
              key={r.template}
              className="grid grid-cols-[minmax(0,1fr)_20px_minmax(0,1fr)] items-center gap-3 rounded-2xl border border-hair-2 bg-ink-0 px-4 py-3 sm:gap-4"
              style={{ boxShadow: "0 12px 28px -22px rgba(10,14,24,0.3)" }}
            >
              <span className="flex min-w-0 items-center gap-3">
                <span className="flex shrink-0 -space-x-1.5">
                  {r.logos.map((l) => (
                    <span key={l.src} className="grid size-9 place-items-center rounded-lg border border-hair-2 bg-ink-0">
                      <Image src={l.src} alt={l.alt} width={l.w} height={l.h} className="h-5 w-auto" />
                    </span>
                  ))}
                </span>
                <span className="min-w-0 text-[14px] leading-snug text-fg-1">{r.stack}</span>
              </span>
              <ArrowRight className="size-4 text-fg-3" aria-hidden />
              <span
                className="min-w-0 rounded-xl px-3 py-2 text-[14px] font-semibold leading-snug"
                style={{ background: `color-mix(in oklab, ${r.tone} 12%, white)`, color: `color-mix(in oklab, ${r.tone} 70%, #0b0e16)` }}
              >
                {r.template}
              </span>
            </li>
          ))}
        </ul>
      </div>
    </section>
  );
}
