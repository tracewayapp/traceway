import { SLOS_SECTIONS } from "@/components/slos/slos-content";
import { Crop, Panel, SlosSplit } from "@/components/slos/slos-parts";

// The two crash-free session objectives in a tinted panel on the left.
export function SlosSessions() {
  return (
    <SlosSplit section={SLOS_SECTIONS.sessions} flip>
      <Panel className="rounded-[20px] md:p-8">
        <Crop crop="sessionRows" frame="partial" className="w-full" />
      </Panel>
    </SlosSplit>
  );
}
