import { section } from "@/components/on-call/on-call-content";
import { Crop, SCHEDULE_PART, SplitRow, Tint } from "@/components/on-call/on-call-parts";

// The schedule card's stacked layers on a tinted panel, the claim beside it.
export function OnCallRotations() {
  return (
    <SplitRow s={section("rotations")} mediaFirst>
      <Tint className="p-5 sm:p-8">
        <Crop c={SCHEDULE_PART} className="w-full" />
      </Tint>
    </SplitRow>
  );
}
