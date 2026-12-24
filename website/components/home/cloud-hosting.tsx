import Image from "next/image";
import Link from "next/link";
import { ArrowRight } from "lucide-react";

import { CLOUD_REGISTER_URL } from "@/lib/home-facts";

// Traceway Cloud: the hosted offer as a split, a dark dashboard with the hosted address pinned to its corner.
export function CloudHosting() {
  return (
    <section className="py-20 md:py-24">
      <div className="wrap grid items-center gap-14 md:grid-cols-[9fr_11fr] lg:gap-16">
        <div>
          <h2 className="max-w-[16ch]">
            You can also let us run Traceway <em>for you on Traceway Cloud.</em>
          </h2>
          <p className="muted mt-4 max-w-[420px] text-pretty">
            It is the same open-source Traceway, and we run the infrastructure behind it.
          </p>
          <div className="mt-8 flex flex-wrap items-center gap-x-5 gap-y-3">
            <Link href={CLOUD_REGISTER_URL} className="btn btn-accent">
              Start for free <ArrowRight className="h-4 w-4" />
            </Link>
            <Link
              href="/cloud"
              className="font-mono text-[13px] text-fg-2 underline-offset-4 hover:text-fg-0 hover:underline"
            >
              See pricing
            </Link>
          </div>
        </div>

        <div className="relative min-w-0 pb-10 md:pb-0">
          <div className="dark-tile rounded-2xl p-1.5 sm:p-2">
            <Image
              src="/images/home/home-hero-issues.webp"
              alt="Traceway Cloud's Issues page with exception groups, trends, event counts and last seen times"
              width={1800}
              height={1180}
              sizes="(min-width: 1280px) 660px, (min-width: 768px) 55vw, 100vw"
              className="block h-auto w-full rounded-[10px]"
            />
          </div>

          <div
            className="absolute bottom-0 left-3 max-w-[calc(100%-24px)] rounded-xl border border-hair-2 bg-ink-0 px-4 py-3.5 sm:left-5 md:-bottom-8 md:-left-8"
            style={{ boxShadow: "0 22px 44px -18px rgba(10, 14, 24, 0.35)" }}
          >
            <div className="font-mono text-[12.5px] text-fg-0">
              <span className="block truncate">cloud.tracewayapp.com</span>
            </div>
            <p className="mt-1.5 text-[13.5px] leading-[1.45] text-fg-1">
              Free up to 10k exceptions and 1 GB a month
            </p>
          </div>
        </div>
      </div>
    </section>
  );
}
