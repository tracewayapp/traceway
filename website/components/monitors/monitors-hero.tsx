import { AuroraBackground } from "@/components/aurora-background";
import { MONITORS_HERO } from "@/components/monitors/monitors-content";
import { MONITORS_IMG, MonitorsHeroButtons, MonitorsTitle, Shot } from "@/components/monitors/monitors-parts";

// The page hero: the words on the left, the Shoply monitors list beside them.
export function MonitorsHero() {
  return (
    <section className="hero hero-product relative">
      <AuroraBackground variant="hero" />
      <div className="wrap relative z-10 pt-6">
        <div className="lg:flex lg:items-center lg:gap-14">
          <div className="shrink-0 lg:w-[42%]">
            <h1>
              <MonitorsTitle t={MONITORS_HERO.title} />
            </h1>
            <p className="hero-sub">{MONITORS_HERO.sub}</p>
            <MonitorsHeroButtons />
            <p className="mt-6 font-mono text-[12px] text-fg-3">{MONITORS_HERO.replaces}</p>
          </div>
          <div className="mt-12 min-w-0 lg:mt-0 lg:flex-1">
            <Shot img={MONITORS_IMG.list} dark priority />
          </div>
        </div>
      </div>
    </section>
  );
}
