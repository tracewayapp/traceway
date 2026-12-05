import { SLOS_SECTIONS } from "@/components/slos/slos-content";
import { Crop, Panel, SlosSplit } from "@/components/slos/slos-parts";

// The three frontend objectives of the Shoply Storefront in a tinted panel on the right.
export function SlosFrontend() {
  return (
    <SlosSplit section={SLOS_SECTIONS.frontend}>
      <Panel className="rounded-[20px] md:p-8">
        <Crop crop="metricRows" frame="partial" className="w-full" />
      </Panel>
    </SlosSplit>
  );
}
