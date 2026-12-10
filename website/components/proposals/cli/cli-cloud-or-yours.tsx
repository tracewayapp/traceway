import Image from "next/image";
import Link from "next/link";
import { ArrowRight } from "lucide-react";

import { CLOUD } from "@/components/home-variants/kit";

// K01 adapted: traceway login signs in to Traceway Cloud by default (cmd/traceway/login.go defaultURL).
export function CliCloudOrYours() {
  return (
    <section
      data-proposal="cli-cloud-or-yours"
      data-code="K01"
      data-title="Log in to Traceway Cloud"
      className="py-20 md:py-24"
    >
      <div className="wrap grid items-center gap-14 md:grid-cols-[9fr_11fr] lg:gap-16">
        <div>
          <h2 className="max-w-[18ch]">
            Log in once <em>and the CLI reads your Traceway Cloud projects.</em>
          </h2>
          <p className="muted mt-4 max-w-[440px] text-pretty">
            <code>traceway login</code> opens Traceway Cloud in your browser,
            and the CLI keeps the token fresh after that.
          </p>
          <div className="mt-8 flex flex-wrap items-center gap-x-5 gap-y-3">
            <Link href={CLOUD.register} className="btn btn-accent">
              Get started <ArrowRight className="h-4 w-4" />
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
              src="/images/home-hero-issues.png"
              alt="Traceway Cloud's Issues page with exception groups, trends, event counts and last seen times"
              width={2760}
              height={1810}
              sizes="(min-width: 768px) 55vw, 100vw"
              className="block h-auto w-full rounded-[10px]"
            />
          </div>

          <div
            className="absolute bottom-0 left-3 max-w-[calc(100%-24px)] rounded-xl border border-hair-2 bg-ink-0 px-4 py-3.5 sm:left-5 md:-bottom-8 md:-left-8"
            style={{ boxShadow: "0 22px 44px -18px rgba(10, 14, 24, 0.35)" }}
          >
            <div className="font-mono text-[12.5px] text-fg-0">
              <span className="block truncate">
                <span className="text-fg-3">$ </span>traceway login
              </span>
            </div>
            <p className="mt-1.5 text-[13.5px] leading-[1.45] text-fg-1">
              Opens cloud.tracewayapp.com to approve the login
            </p>
          </div>
        </div>
      </div>
    </section>
  );
}
