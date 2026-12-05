import { AuroraBackground } from "@/components/aurora-background";
import { FLEET_HERO } from "@/components/fleet/fleet-content";
import { HeroButtons, TwoTone } from "@/components/fleet/fleet-parts";

// The headline centred with both buttons, handing off to the tabbed showcase under it.
export function FleetHero() {
  return (
    <section className="hero hero-product relative isolate">
      <AuroraBackground variant="hero" />
      <div className="wrap relative z-10">
        <div className="mx-auto flex max-w-4xl flex-col items-center pt-10 text-center">
          <h1 style={{ fontSize: "clamp(40px, 5.4vw, 74px)" }}>
            <TwoTone t={FLEET_HERO.title} />
          </h1>
          <p className="hero-sub mx-auto text-pretty" style={{ maxWidth: 680 }}>
            {FLEET_HERO.sub}
          </p>
          <HeroButtons className="justify-center" />
          <p className="mt-6 font-mono text-[12px] text-fg-3">{FLEET_HERO.replaces}</p>
        </div>
      </div>
    </section>
  );
}
