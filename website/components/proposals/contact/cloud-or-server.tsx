import Link from "next/link";
import { ArrowRight } from "lucide-react";

import { CLOUD } from "@/components/home-variants/kit";

function PlanRow({
  name,
  price,
  per,
  lines,
}: {
  name: string;
  price: string;
  per?: string;
  lines: string[];
}) {
  return (
    <div className="flex items-baseline justify-between gap-6 border-t border-hair py-5">
      <div className="whitespace-nowrap">
        <div className="font-mono text-[12px] text-fg-3">{name}</div>
        <span className="text-[30px] font-semibold tracking-[-0.03em] text-fg-0">
          {price}
        </span>
        {per ? (
          <span className="ml-1.5 font-mono text-[12px] text-fg-3">{per}</span>
        ) : null}
      </div>
      <ul className="text-right font-mono text-[12.5px] leading-[1.7] text-fg-2">
        {lines.map((l) => (
          <li key={l}>{l}</li>
        ))}
      </ul>
    </div>
  );
}

// For people who want to start before a call: Traceway Cloud's plans and one way in.
export function ContactCloudOrServer() {
  return (
    <section
      data-proposal="contact-cloud-or-server"
      data-code="NEW"
      data-title="Start on Cloud without the call"
      className="py-20 md:py-24"
    >
      <div className="wrap grid items-center gap-12 md:grid-cols-[9fr_11fr] lg:gap-16">
        <div className="min-w-0">
          <h2 className="max-w-[18ch]">
            You can start before we talk <em>on Traceway Cloud.</em>
          </h2>
          <p className="muted mt-4 max-w-[440px] text-pretty">
            Create an account, point your apps at it and book the call once you
            have data to look at together.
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

        <div
          className="min-w-0 rounded-2xl border border-hair-2 bg-ink-0 p-6 md:p-8"
          style={{ boxShadow: "0 24px 48px -32px rgba(10, 14, 24, 0.3)" }}
        >
          <h3>Traceway Cloud</h3>
          <p className="mt-1 font-mono text-[12px] text-fg-3">
            We run it for you, billed on exceptions and GB ingested
          </p>
          <div className="mt-6 border-b border-hair">
            <PlanRow
              name="Starter"
              price={CLOUD.free.price}
              lines={[CLOUD.free.exceptions, CLOUD.free.ingest]}
            />
            <PlanRow
              name="Premium"
              price={CLOUD.premium.price}
              per={CLOUD.premium.per}
              lines={[
                CLOUD.premium.exceptions,
                CLOUD.premium.ingest,
                CLOUD.premium.overage,
              ]}
            />
          </div>
          <p className="mt-5 font-mono text-[12px] text-fg-3">
            Nothing is charged per host or per seat.
          </p>
        </div>
      </div>
    </section>
  );
}
