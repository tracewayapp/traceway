import { section } from "@/components/on-call/on-call-content";
import { Crop, Partial, RULES_TABLE, SplitRow, TEST_DIALOG, Tint } from "@/components/on-call/on-call-parts";

// The rules list with one rule on the paging channel, and the Test dialog under it.
export function OnCallRules() {
  return (
    <SplitRow s={section("rules")} mediaFirst>
      <Tint className="p-5 sm:p-8">
        <Crop c={RULES_TABLE} className="w-full" />
        <Partial img={TEST_DIALOG} className="max-w-[420px] self-end" />
      </Tint>
    </SplitRow>
  );
}
