import Image from "next/image";
import Link from "next/link";
import { ArrowRight } from "lucide-react";

import { AuroraBackground } from "@/components/aurora-background";
import { ReplacesLine } from "@/components/home-variants/kit";
import { Crop, FRAME_HERO } from "@/components/stack-traces/stack-traces-parts";
import { CLOUD_REGISTER_URL } from "@/lib/home-facts";

export const SYMBOLICATOR_DOCS = "https://docs.tracewayapp.com/symbolicator";

// The issue page down to its replay card: sidebar, title, the frame mapped to CheckoutPage.jsx.
const ISSUE_CROP = {
  src: "/images/stack-traces/stack-traces-issue-detail.webp",
  alt: "A minified React TypeError in Shoply Storefront, its stack trace resolved to ../../src/CheckoutPage.jsx at line 10:40 with 9 react-dom library frames folded",
  width: 2880,
  height: 1800,
  box: { x: 0, y: 0, w: 2880, h: 1200 },
};

// Split hero: a short line for frontend and mobile developers, a web issue and an Android trace beside it.
export function SymbolicationHero() {
  return (
    <section
      className="hero hero-product relative isolate"
      data-proposal="symbolication-hero"
      data-code="NEW"
      data-title="Split hero with resolved traces"
    >
      <AuroraBackground variant="hero" />
      <div className="wrap relative z-10 pt-6">
        <div className="lg:flex lg:items-center lg:gap-14">
          <div className="shrink-0 lg:w-[38%]">
            <h1>
              Read your web and mobile crashes <em>in the code you wrote.</em>
            </h1>
            <p className="hero-sub text-pretty">
              Upload source maps, dSYMs, R8 mappings or Flutter symbols, and
              every release error opens on your file, line and function.
            </p>
            <div className="hero-cta-row">
              <Link href={CLOUD_REGISTER_URL} className="btn btn-accent">
                Get started <ArrowRight className="h-4 w-4" />
              </Link>
              <Link href={SYMBOLICATOR_DOCS} className="btn btn-ghost">
                Read the docs
              </Link>
            </div>
            <ReplacesLine tools={["Sentry"]} className="mt-6" />
          </div>
          <div className="relative mt-12 min-w-0 lg:mb-10 lg:mt-0 lg:flex-1">
            <Crop
              {...ISSUE_CROP}
              priority
              className="rounded-[12px] bg-white"
              style={FRAME_HERO}
            />
            <div
              className="absolute -bottom-10 -left-8 hidden w-[54%] overflow-hidden rounded-[12px] bg-white lg:block"
              style={FRAME_HERO}
            >
              <Image
                src="/images/stack-traces/stack-traces-android-deobfuscated.webp"
                alt="An obfuscated Android TokenizeException retraced to CardTokenizer.kt line 33, PaymentSheet.kt line 93 and CheckoutActivity.kt line 149"
                width={1564}
                height={684}
                className="block h-auto w-full"
              />
            </div>
          </div>
        </div>
      </div>
    </section>
  );
}
