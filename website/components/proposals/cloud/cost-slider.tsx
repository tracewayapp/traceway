import { TopShade } from "@/components/band-decor";
import { CloudCostCalculator } from "@/components/proposals/cloud/cost-slider-client";

// K06 for /cloud: a slider that turns a monthly ingest volume into the exact Cloud bill.
export function CostSlider() {
  return (
    <section
      className="relative py-24 md:py-28"
      data-proposal="cloud-cost-slider"
      data-code="K06"
      data-title="What your volume costs"
    >
      <TopShade />
      <div className="wrap grid items-center gap-12 md:grid-cols-[5fr_6fr] lg:gap-16">
        <div>
          <h2 className="max-w-[18ch]">
            See what Traceway Cloud costs{" "}
            <em>for your volume before you sign up.</em>
          </h2>
          <p className="muted mt-4 max-w-[420px] text-pretty">
            Premium includes 1M exceptions a month, and more than that needs
            Enterprise.
          </p>
          <p className="mt-6 font-mono text-[12.5px] text-fg-3">
            # overage stays off until you turn it on
          </p>
        </div>
        <div className="min-w-0">
          <CloudCostCalculator />
        </div>
      </div>
    </section>
  );
}
