import { FeatureRow } from "@/components/feature-row";
import { STACK_REPLAY } from "@/components/stack-traces/stack-traces-content";
import { Partial, STACK_IMG, TwoTone } from "@/components/stack-traces/stack-traces-parts";

// FeatureRow: the replay in the tinted panel, with the session's log under it from sm up.
export function StackTracesReplay() {
  return (
    <section className="wrap">
      <FeatureRow
        title={<TwoTone t={STACK_REPLAY.title} />}
        description={STACK_REPLAY.description}
        bullets={STACK_REPLAY.bullets}
      >
        <div className="space-y-4 p-4 sm:p-7 md:p-10">
          <Partial img={STACK_IMG.replay} max={640} />
          <div className="hidden sm:block">
            <Partial img={STACK_IMG.context} max={640} />
          </div>
        </div>
      </FeatureRow>
    </section>
  );
}
