import { section } from "@/components/on-call/on-call-content";
import { DarkPanel, DarkShot, SplitRow } from "@/components/on-call/on-call-parts";

// Current and next on-call, the dark team card on black (no light capture exists).
export function OnCallWho() {
  const s = section("who");
  return (
    <SplitRow s={s}>
      {s.image ? (
        <DarkPanel className="p-6 sm:p-10">
          <DarkShot img={s.image} className="max-w-[500px]" />
        </DarkPanel>
      ) : null}
    </SplitRow>
  );
}
