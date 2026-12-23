import { AuroraBackground } from "@/components/aurora-background";
import { SLOS_HERO } from "@/components/slos/slos-content";
import { HeroButtons, Shot, Two } from "@/components/slos/slos-parts";

// The headline large on the left, the paragraph, buttons and Replaces line in a right column, and the
// Shoply Storefront SLOs page as one full light window under both.
export function SlosHero() {
  return (
    <>
      <section className="hero relative isolate" style={{ paddingBottom: 48 }}>
        <AuroraBackground variant="hero" />
        <div className="wrap relative z-10">
          <div className="mt-10 grid gap-8 lg:grid-cols-[minmax(0,1.5fr)_minmax(0,1fr)] lg:items-end lg:gap-16">
            <h1 style={{ fontSize: "clamp(38px, 5vw, 68px)", lineHeight: 1.02, letterSpacing: "-0.035em" }}>
              <Two t={SLOS_HERO.title} />
            </h1>
            <div className="lg:pb-2">
              <p className="text-[16px] leading-[1.6] text-fg-1 text-pretty">{SLOS_HERO.sub}</p>
              <HeroButtons className="mt-7" />
              <p className="mt-6 font-mono text-[12px] text-fg-3">{SLOS_HERO.replaces}</p>
            </div>
          </div>
        </div>
      </section>

      <section className="pb-24 md:pb-28" aria-label="The SLOs page">
        <div className="wrap">
          <Shot shot="storefrontObjectives" frame="hero" priority sizes="(min-width: 1180px) 1120px, 100vw" className="mx-auto max-w-[1120px]" />
        </div>
      </section>
    </>
  );
}
