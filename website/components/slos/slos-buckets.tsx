import { SLOS_SECTIONS } from "@/components/slos/slos-content";
import { Crop, Panel, SlosSplit } from "@/components/slos/slos-parts";

// The breached Checkout availability objective, its SLI under target and its budget overspent, on the left.
export function SlosBuckets() {
  return (
    <SlosSplit section={SLOS_SECTIONS.buckets} flip>
      <Panel className="rounded-[20px] md:p-8">
        <Crop crop="checkoutBreachedTop" phone="checkoutBreachedTiles" frame="partial" className="w-full" />
      </Panel>
    </SlosSplit>
  );
}
