import { section } from "@/components/on-call/on-call-content";
import { Crop, SHEET, SplitRow, Tint } from "@/components/on-call/on-call-parts";

// The open page, its escalation chain and every delivery, on a tinted panel.
export function OnCallRecord() {
  return (
    <SplitRow s={section("record")} mediaFirst>
      <Tint className="md:p-12">
        <Crop c={SHEET} className="w-full max-w-[470px]" />
      </Tint>
    </SplitRow>
  );
}
