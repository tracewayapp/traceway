import { FeatureRow } from "@/components/feature-row";
import { STACK_GROUPING } from "@/components/stack-traces/stack-traces-content";
import { Crop, FRAME_PARTIAL, STACK_CROP, TwoTone } from "@/components/stack-traces/stack-traces-parts";

// Reversed FeatureRow: the issue page cropped to its hash and stack trace.
export function StackTracesGrouping() {
  return (
    <section className="wrap">
      <FeatureRow
        reverse
        title={<TwoTone t={STACK_GROUPING.title} />}
        description={STACK_GROUPING.description}
        bullets={STACK_GROUPING.bullets}
      >
        <div className="p-4 sm:p-7 md:p-10">
          <Crop {...STACK_CROP.grouping} className="rounded-[10px] bg-white" style={FRAME_PARTIAL} />
        </div>
      </FeatureRow>
    </section>
  );
}
