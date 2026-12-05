import { AuroraBackground } from "@/components/aurora-background";
import { STACK_HERO } from "@/components/stack-traces/stack-traces-content";
import { Crop, FRAME_HERO, HeroButtons, Replaces, STACK_CROP, TwoTone } from "@/components/stack-traces/stack-traces-parts";

// Left-aligned hero with the Storefront issue list beside the copy.
export function StackTracesHero() {
  return (
    <section className="hero hero-product relative isolate">
      <AuroraBackground variant="hero" />
      <div className="wrap relative z-10">
        <div className="lg:flex lg:items-center lg:gap-14">
          <div className="shrink-0 lg:w-[42%]">
            <h1>
              <TwoTone t={STACK_HERO.h1} />
            </h1>
            <p className="hero-sub">{STACK_HERO.sub}</p>
            <HeroButtons />
            <Replaces />
          </div>
          <div className="mt-12 min-w-0 lg:mt-0 lg:flex-1">
            <Crop {...STACK_CROP.storefrontTop} priority className="rounded-[12px] bg-white" style={FRAME_HERO} />
          </div>
        </div>
      </div>
    </section>
  );
}
