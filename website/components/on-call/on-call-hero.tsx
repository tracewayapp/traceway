import { AuroraBackground } from "@/components/aurora-background";
import { ON_CALL_HERO } from "@/components/on-call/on-call-content";
import { HeroButtons, HeroShot, Title, WINDOW_SCHEDULE } from "@/components/on-call/on-call-parts";

// Split hero: the headline big on the left, the light schedule window beside it.
export function OnCallHero() {
  return (
    <section className="hero relative overflow-hidden" style={{ paddingBottom: 72 }}>
      <AuroraBackground variant="hero" />
      <div className="wrap relative z-10">
        <div className="grid items-center gap-12 pt-6 lg:grid-cols-[minmax(0,5fr)_minmax(0,7fr)] lg:gap-14">
          <div className="min-w-0">
            <h1 style={{ fontSize: "clamp(40px, 4.8vw, 66px)", lineHeight: 1.02, letterSpacing: "-0.035em" }}>
              <Title t={ON_CALL_HERO.title} />
            </h1>
            <p className="hero-sub text-pretty">{ON_CALL_HERO.sub}</p>
            <HeroButtons />
            <p className="mt-6 font-mono text-[12px] text-fg-3">{ON_CALL_HERO.replaces}</p>
          </div>
          <div className="min-w-0">
            <HeroShot img={WINDOW_SCHEDULE} priority />
          </div>
        </div>
      </div>
    </section>
  );
}
