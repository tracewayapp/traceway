import type { Metadata } from "next";

import { TopShade } from "@/components/band-decor";
import { CobaltCall } from "@/components/cobalt-call";
import { RelatedReading } from "@/components/related-reading";
import { FaqList } from "@/components/faq-list";
import { FaqStructuredData } from "@/components/faq-structured-data";
import { ProductMarquee } from "@/components/product-marquee";
import { SectionHead } from "@/components/section-head";
import {
  SymbolicationHero,
  SYMBOLICATOR_DOCS,
} from "@/components/proposals/symbolication/symbolication-hero";
import { SymbolicationBeforeAfterPanels } from "@/components/proposals/symbolication/before-after";
import { PlatformsP10 } from "@/components/proposals/symbolication/platforms-p10";
import { ReadableChapter } from "@/components/proposals/symbolication/readable-chapter";
import { PlatformGrid } from "@/components/proposals/symbolication/platform-grid";
import { SymbolicationOtelPipe } from "@/components/proposals/symbolication/otel-pipe";

export const metadata: Metadata = {
  title: "Stack Trace Symbolication · Traceway",
  description:
    "Open-source, OpenTelemetry-compatible symbolication for JavaScript source maps, Flutter .symbols files, iOS/Swift dSYM debug symbols, and Android R8/ProGuard mapping files. Resolve minified production errors and stripped native crashes back to the original file, line, and function at ingest. Pure Go, built to be fast.",
};

const FAQ = [
  {
    q: "What is stack trace symbolication?",
    a: "Production JavaScript ships minified, so browsers report errors as positions in the bundle, like app.min.js:1:63 inside a function called n. Symbolication uses the debug files from your build to translate those frames back to the original file, line, column, and function name. Release builds of iOS, Android and Flutter apps strip or rename the same information, and their dSYMs, mapping files and .symbols files bring it back.",
  },
  {
    q: "How do source maps get into Traceway?",
    a: "Run npx traceway-sourcemaps --directory ./dist after your build, in CI or locally. It uploads every .map file and its sibling bundle. Under the hood it is a single multipart HTTP endpoint, so plain curl works from any pipeline. Uploads authenticate with a per-project upload token you can revoke.",
  },
  {
    q: "How does Traceway pick the right map for a deploy?",
    a: "By debug ID when the bundle has one. @tracewayapp/bundler-plugin embeds an ECMA-426 debug ID into each bundle and its map for Vite, Rollup and webpack, and bundles processed by Sentry's tooling are read too. A frame then resolves only against the map from its own build. Without a debug ID, the map is matched by file name.",
  },
  {
    q: "Does it work with OpenTelemetry?",
    a: "Yes, twice over. Errors arriving at Traceway over OTLP are symbolicated at ingest. And the engine ships as a standalone OpenTelemetry Collector processor that is drop-in compatible with Honeycomb's source_map_symbolicator, so you can symbolicate inside your own pipeline, with or without Traceway behind it.",
  },
  {
    q: "Does it symbolicate Dart and Flutter?",
    a: "Yes. Build with --obfuscate and --split-debug-info, then run dart run traceway:upload_symbols to upload the .symbols files. The same engine resolves the bare instruction offsets of an obfuscated Flutter crash back to named Dart frames, with inline calls expanded.",
  },
  {
    q: "Does it symbolicate iOS and Swift crashes?",
    a: "Yes. Upload your build's .dSYM and the same engine resolves stripped Swift and Objective-C crash addresses back to file, line, and function, with inline frames expanded. dSYMs upload through the same per-project token as your source maps, so a single Xcode build phase or a curl in CI keeps every release symbolicated.",
  },
  {
    q: "Does it symbolicate Android crashes?",
    a: "Yes. Release builds run R8, which renames classes and rewrites line numbers, so crashes arrive obfuscated. Upload the build's mapping.txt and the same engine retraces every frame back to the original class, method, file, and line, expanding the calls R8 inlined. The com.tracewayapp.symbols Gradle plugin injects a per-build UUID and uploads the mapping for you. On the OpenTelemetry path it reads the same app.debug.proguard_uuid attribute as Honeycomb, so a migrating app keeps its instrumentation.",
  },
  {
    q: "How fast is it?",
    a: "Each map is compiled once into a .tw file that is memory-mapped from disk. In the benchmark in the repo, disk mode holds about 30,000 JavaScript stack traces a second while fresh builds keep evicting the cache. The tables and the harness are at docs.tracewayapp.com/symbolicator/performance.",
  },
  {
    q: "Are my source maps exposed publicly?",
    a: "No. Maps are uploaded to your Traceway instance's blob storage and used server-side only. They are never served to browsers, so you can keep .map files out of your deployed assets entirely.",
  },
  {
    q: "What happens to errors from a build without maps?",
    a: "They stay minified but still group correctly. Column numbers keep frames distinct on line one, and resolved function names are excluded from the grouping hash, so existing groups do not reshuffle when you upload maps later.",
  },
];

export default function SymbolicationPage() {
  return (
    <main className="relative">
      <SymbolicationHero />

      <div className="band-light">
        <div
          className="relative"
          data-proposal="symbolication-before-after"
          data-code="NEW"
          data-title="Minified frames, cobalt arrow, yours"
        >
          <TopShade />
          <SymbolicationBeforeAfterPanels />
        </div>
        <PlatformsP10 />
        <ReadableChapter />
        <PlatformGrid />
        <SymbolicationOtelPipe />
      </div>

      <section
        className="py-20 md:py-24"
        aria-label="Product screens"
        data-proposal="symbolication-marquee"
        data-code="S05"
        data-title="The rest of Traceway"
      >
        <ProductMarquee />
      </section>

      <section
        className="wrap pt-10 pb-24"
        data-proposal="symbolication-faq"
        data-code="SITE"
        data-title="Questions about symbolication"
      >
        <div className="mx-auto max-w-3xl">
          <SectionHead align="center" title="Questions about symbolication" />
          <div className="mt-4">
            <FaqList items={FAQ} />
          </div>
        </div>
        <FaqStructuredData items={FAQ} />
      </section>

      <RelatedReading slugs={["deep-dive-into-the-sourcemaps", "system-design-of-a-symbolicator", "flutter-symbolication"]} />

      <div
        data-proposal="symbolication-call"
        data-code="C01"
        data-title="Bring your worst crash"
      >
        <CobaltCall
          title="Bring your least readable crash."
          description="Bring a stack trace from your release build to a 30-minute call, and we will set up its symbol upload with you."
          docsHref={SYMBOLICATOR_DOCS}
        />
      </div>
    </main>
  );
}
