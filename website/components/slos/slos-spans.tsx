import { SLOS_SECTIONS } from "@/components/slos/slos-content";
import { Panel, Shot, SlosSplit } from "@/components/slos/slos-parts";

// The New SLO form with its Preview last 24h button, on the right.
export function SlosSpans() {
  return (
    <SlosSplit section={SLOS_SECTIONS.spans}>
      <Panel className="rounded-[20px] md:p-12">
        <Shot shot="newSloForm" frame="partial" className="w-full max-w-[500px]" />
      </Panel>
    </SlosSplit>
  );
}
