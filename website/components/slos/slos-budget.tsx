import { SLOS_SECTIONS } from "@/components/slos/slos-content";
import { Crop, Panel, SlosSplit } from "@/components/slos/slos-parts";

// The detail page of an objective down to its error budget chart, on the left.
export function SlosBudget() {
  return (
    <SlosSplit section={SLOS_SECTIONS.budget} flip>
      <Panel className="rounded-[20px] md:p-10">
        <Crop crop="storefrontCharts" frame="partial" className="w-full max-w-[540px]" />
      </Panel>
    </SlosSplit>
  );
}
