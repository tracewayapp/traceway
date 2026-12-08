import { SectionHead } from "@/components/section-head";
import { STACK_ISSUES } from "@/components/stack-traces/stack-traces-content";
import { CropShot, STACK_CROP, STACK_IMG, Shot, TwoTone } from "@/components/stack-traces/stack-traces-parts";

// The page's one collage: the organization list with backend and browser rows behind, the
// every-platform strip with Android and iOS issues in front of it.
export function StackTracesIssueList() {
  return (
    <section className="wrap py-20">
      <SectionHead title={<TwoTone t={STACK_ISSUES.title} />} description={STACK_ISSUES.description} />
      <div className="mx-auto max-w-5xl">
        <div className="md:flex md:items-start">
          <div className="relative z-0 md:w-[60%]">
            <CropShot crop={STACK_CROP.orgTable} />
          </div>
          <div className="relative z-10 mt-6 md:-ml-[22%] md:mt-32 md:w-[62%]">
            <Shot img={STACK_IMG.everyPlatform} />
          </div>
        </div>
      </div>
    </section>
  );
}
