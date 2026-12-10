import Link from "next/link";
import { ArrowRight } from "lucide-react";

import { VideoPlayer } from "@/components/video-player";

const SKILLS_GUIDE = "https://docs.tracewayapp.com/learn/skills";

// The live DemoVideo (components/agents/demo-video.tsx), without its install command and its link back to this page.
export function SkillsDemoVideo() {
  return (
    <section
      data-proposal="agent-skills-video"
      data-code="A08"
      data-title="Watch the skills work"
      className="py-20 md:py-24"
    >
      <div className="wrap">
        <div className="mx-auto max-w-[760px] text-center">
          <h2>
            Watch an agent set up Traceway{" "}
            <em>and walk a bug to its root cause.</em>
          </h2>
        </div>

        <div className="mx-auto mt-12 max-w-[1040px]">
          <VideoPlayer
            src="/videos/agent-skills-demo.mp4"
            poster="/videos/agent-skills-demo.jpg"
          />
        </div>

        <div className="mt-10 flex justify-center">
          <Link href={SKILLS_GUIDE} className="btn btn-ghost">
            Read the skills guide
            <ArrowRight className="h-4 w-4" />
          </Link>
        </div>
      </div>
    </section>
  );
}
