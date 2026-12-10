"use client";

import { useId, useState } from "react";
import Link from "next/link";
import { ArrowRight } from "lucide-react";

import { CLOUD } from "@/components/home-variants/kit";
import { servicesPricing } from "@/lib/services-pricing";

const MAX_GB = 500;
const FREE_GB = 1;
const PREMIUM_GB = 150;
const PREMIUM_CENTS = 2499;
const OVERAGE_CENTS_PER_GB = 25;

const GREEN = "#22e0a8";
const COBALT = "#7b98ff";
const AMBER = "#ffd166";

// Whole cents throughout so the total never picks up floating point noise.
function costCents(gb: number) {
  if (gb <= FREE_GB) return 0;
  if (gb <= PREMIUM_GB) return PREMIUM_CENTS;
  return PREMIUM_CENTS + OVERAGE_CENTS_PER_GB * (gb - PREMIUM_GB);
}

function dollars(cents: number) {
  return `$${(cents / 100).toLocaleString("en-US", { minimumFractionDigits: 2, maximumFractionDigits: 2 })}`;
}

const pct = (gb: number) => `${(gb / MAX_GB) * 100}%`;

/** Monthly cost of Traceway Cloud for a chosen ingest volume. */
export function CloudCostCalculator() {
  const id = useId();
  const [gb, setGb] = useState(40);

  const cents = costCents(gb);
  const plan = gb <= FREE_GB ? "Starter" : "Premium";
  const over = Math.max(0, gb - PREMIUM_GB);
  const tone = gb <= FREE_GB ? GREEN : over > 0 ? AMBER : COBALT;

  return (
    <div className="dark-tile rounded-2xl p-5 sm:p-8">
      <div className="flex flex-wrap items-baseline justify-between gap-x-4 gap-y-1">
        <label htmlFor={id} className="font-mono text-[12.5px] text-fg-2">
          Data ingested a month
        </label>
        <span className="font-mono text-[15px] text-fg-0">{gb} GB</span>
      </div>

      <input
        id={id}
        type="range"
        min={0}
        max={MAX_GB}
        step={1}
        value={gb}
        onChange={(e) => setGb(Number(e.target.value))}
        className="mt-4 block w-full cursor-pointer"
        style={{ accentColor: "#7b98ff" }}
      />

      <div
        className="relative mt-3 h-1.5 overflow-hidden rounded-full"
        aria-hidden
      >
        <span
          className="absolute inset-y-0 left-0"
          style={{ width: pct(FREE_GB), minWidth: 3, background: GREEN }}
        />
        <span
          className="absolute inset-y-0"
          style={{
            left: pct(FREE_GB),
            width: pct(PREMIUM_GB - FREE_GB),
            background: COBALT,
          }}
        />
        <span
          className="absolute inset-y-0"
          style={{
            left: pct(PREMIUM_GB),
            right: 0,
            background: AMBER,
            opacity: 0.85,
          }}
        />
      </div>
      <div
        className="relative mt-2 h-4 font-mono text-[11px] text-fg-3"
        aria-hidden
      >
        <span className="absolute left-0">0</span>
        <span
          className="absolute -translate-x-1/2"
          style={{ left: pct(PREMIUM_GB) }}
        >
          150 GB
        </span>
        <span className="absolute right-0">500 GB</span>
      </div>

      <div className="mt-8 border-t border-hair pt-6">
        <div className="flex flex-wrap items-baseline gap-x-3 gap-y-1">
          <span
            className="text-[44px] font-semibold leading-none tracking-[-0.035em] text-fg-0"
            aria-live="polite"
          >
            {cents === 0 ? "Free" : dollars(cents)}
          </span>
          {cents > 0 ? (
            <span className="font-mono text-[12.5px] text-fg-3">/ month</span>
          ) : null}
        </div>
        <div className="mt-3 flex items-center gap-2 font-mono text-[12.5px] text-fg-1">
          <span
            className="size-2.5 shrink-0 rounded-full"
            style={{ background: tone }}
          />
          <span>
            {plan}
            {plan === "Starter"
              ? ", 10k exceptions and 1 GB included"
              : ", 1M exceptions and 150 GB included"}
          </span>
        </div>
        {over > 0 ? (
          <p className="mt-2 font-mono text-[12.5px] leading-[1.6] text-fg-2">
            {dollars(PREMIUM_CENTS)} + {over} GB × $0.25 with overage turned on
          </p>
        ) : null}
      </div>

      <div className="mt-8 flex flex-wrap items-center gap-x-5 gap-y-3">
        <Link
          href={CLOUD.register}
          className="btn"
          style={{ background: "#f4f6fb", color: "#05070c" }}
        >
          Get started <ArrowRight className="h-4 w-4" />
        </Link>
        <a
          href={servicesPricing.bookingUrl}
          target="_blank"
          rel="noopener noreferrer"
          className="font-mono text-[13px] text-a2 underline-offset-4 hover:underline"
        >
          Talk to us about Enterprise
        </a>
      </div>
    </div>
  );
}
