import Link from "next/link";
import { ArrowRight } from "lucide-react";

import { SkillInstallCommand } from "@/components/skill-install-command";
import { VideoPlayer } from "@/components/video-player";

// An agent setting up Traceway and walking a bug to its root cause, on video.
export function DemoVideo() {
  return (
    <section className="py-20 md:py-24">
      <div className="wrap">
        <div className="mx-auto max-w-[760px] text-center">
          <h2>
            Watch an agent set up Traceway <em>and walk a bug to its root cause.</em>
          </h2>
        </div>

        <div className="mx-auto mt-12 max-w-[1040px]">
          <VideoPlayer src="/videos/agent-skills-demo.mp4" poster="/videos/agent-skills-demo.jpg" />
        </div>

        <div className="mx-auto mt-10 flex max-w-[640px] flex-col items-center gap-4 sm:flex-row sm:justify-center">
          <SkillInstallCommand className="w-full sm:w-auto" />
          <Link href="/product/agent-skills" className="btn btn-ghost">
            Explore Agent Skills
            <ArrowRight className="h-4 w-4" />
          </Link>
        </div>
      </div>
    </section>
  );
}
