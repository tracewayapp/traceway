import Image from "next/image";
import Link from "next/link";
import { ArrowRight } from "lucide-react";

import { SYMBOLICATOR_DOCS } from "@/components/proposals/symbolication/symbolication-hero";

type Tile = { name: string; src?: string; width?: number; height?: number };

// Languages, frameworks and bundlers whose traces resolve; names without a logo file are mono text tiles.
const TILES: Tile[] = [
  {
    name: "JavaScript",
    src: "/images/frameworks/javascript.png",
    width: 45,
    height: 45,
  },
  { name: "TypeScript" },
  {
    name: "Node.js",
    src: "/images/frameworks/node.png",
    width: 256,
    height: 256,
  },
  { name: "React", src: "/images/frameworks/react.png", width: 45, height: 40 },
  {
    name: "Next.js",
    src: "/images/frameworks/nextjs.png",
    width: 45,
    height: 45,
  },
  {
    name: "Svelte",
    src: "/images/frameworks/svelte.png",
    width: 45,
    height: 45,
  },
  { name: "Vue" },
  {
    name: "jQuery",
    src: "/images/frameworks/jquery.png",
    width: 45,
    height: 45,
  },
  { name: "Vite" },
  {
    name: "Android",
    src: "/images/frameworks/android.png",
    width: 45,
    height: 36,
  },
  { name: "Kotlin" },
  { name: "Java" },
  { name: "webpack" },
  {
    name: "Swift",
    src: "/images/frameworks/swift.png",
    width: 200,
    height: 171,
  },
  { name: "Objective-C" },
  {
    name: "Flutter",
    src: "/images/frameworks/flutter.png",
    width: 52,
    height: 64,
  },
  { name: "Dart" },
  { name: "React Native" },
  { name: "Rollup" },
];

// L12: a logo grid with a cobalt text tile set into it.
export function PlatformGrid() {
  return (
    <section
      className="pb-20 pt-12 md:pt-16"
      data-proposal="symbolication-grid"
      data-code="L12"
      data-title="What gets symbolicated"
    >
      <div className="wrap">
        <h2 className="mx-auto max-w-[22ch] text-center">
          Ship it minified, stripped or obfuscated{" "}
          <em>and read it like source.</em>
        </h2>
        <div className="mt-12 grid grid-flow-row-dense grid-cols-4 gap-2.5 md:grid-cols-6 md:gap-3 lg:grid-cols-9">
          <div
            className="col-span-4 col-start-1 row-span-2 row-start-2 flex flex-col justify-between rounded-[18px] p-5 md:col-start-2 md:p-7 lg:col-start-5"
            style={{ background: "var(--cobalt)", color: "#ffffff" }}
          >
            <p
              className="font-semibold"
              style={{
                color: "#ffffff",
                fontSize: "clamp(19px, 2.2vw, 30px)",
                lineHeight: 1.12,
                letterSpacing: "-0.025em",
              }}
            >
              One upload token covers source maps, dSYMs, R8 mappings and
              Flutter symbols.
            </p>
            <div className="mt-4">
              <Link
                href={SYMBOLICATOR_DOCS}
                className="btn btn-sm cobalt-btn"
                style={{ fontSize: 13, padding: "8px 14px" }}
              >
                See the upload for your platform
                <ArrowRight className="h-3.5 w-3.5" />
              </Link>
            </div>
          </div>
          {TILES.map((t) => (
            <div
              key={t.name}
              title={t.name}
              className="flex aspect-square items-center justify-center rounded-[14px] p-1 text-center"
              style={{
                background: "var(--ink-1)",
                border: "1px solid var(--hair)",
              }}
            >
              {t.src ? (
                <Image
                  src={t.src}
                  alt={t.name}
                  width={t.width}
                  height={t.height}
                  className="h-8 w-auto max-w-[62%] object-contain md:h-10"
                />
              ) : (
                <span className="font-mono text-[11px] font-medium leading-tight text-fg-0 sm:text-[13px] md:text-[14px]">
                  {t.name}
                </span>
              )}
            </div>
          ))}
        </div>
      </div>
    </section>
  );
}
