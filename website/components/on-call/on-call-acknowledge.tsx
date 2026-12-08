import { section } from "@/components/on-call/on-call-content";
import { ACK_CARD, Crop, DarkPanel, SplitRow } from "@/components/on-call/on-call-parts";

// The claim, then the dark acknowledge card on a black panel (no light capture exists).
export function OnCallAcknowledge() {
  return (
    <SplitRow s={section("acknowledge")}>
      <DarkPanel className="p-6 sm:p-12">
        <Crop c={ACK_CARD} frame="none" className="mx-auto w-full max-w-[540px] rounded-[12px]" />
      </DarkPanel>
    </SplitRow>
  );
}
