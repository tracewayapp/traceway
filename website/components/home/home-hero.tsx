import Link from "next/link";
import Image from "next/image";
import { ArrowRight, Github } from "lucide-react";

import { AuroraBackground } from "@/components/aurora-background";
import { SnowGarland } from "@/components/giving-garland";
import { GITHUB_URL } from "@/lib/links";
import { CLOUD_REGISTER_URL } from "@/lib/home-facts";

export function HomeHero() {
  return (
    <section className="hero relative">
      <AuroraBackground variant="hero" />
      <SnowGarland className="holiday absolute inset-x-0 top-0 h-[72px]" />
      <div className="wrap relative z-10">
        <div className="mx-auto flex max-w-4xl flex-col items-center text-center">
          <Image
            src="/images/frameworks/otel.png"
            alt="OpenTelemetry logo"
            width={56}
            height={56}
            priority
            className="mt-6"
          />
          <h1 className="mt-8">
            Open-source observability <em>for OpenTelemetry.</em>
          </h1>
          <p className="hero-sub text-pretty">
            Self-host logs, traces, metrics and session replay in one container,
            or run them on Traceway Cloud.
          </p>
          <div className="hero-cta-row justify-center">
            <Link href={CLOUD_REGISTER_URL} className="btn btn-accent">
              Start for free <ArrowRight className="h-4 w-4" aria-hidden />
            </Link>
            <Link href={GITHUB_URL} target="_blank" rel="noopener noreferrer" className="btn btn-ghost">
              <Github className="h-4 w-4" aria-hidden /> Run it yourself
            </Link>
          </div>
        </div>
      </div>
    </section>
  );
}
