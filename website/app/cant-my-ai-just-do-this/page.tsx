import type { Metadata } from "next";

import { LightsOnStack } from "@/components/lights-on-stack";
import { ThreeWays } from "@/components/agents/three-ways";
import { AuroraBackground } from "@/components/aurora-background";
import { BandOrnaments, TopShade } from "@/components/band-decor";
import { CobaltCall } from "@/components/cobalt-call";
import { VideoPlayer } from "@/components/video-player";
import {
  AI_CAN_SEE_ONE_LINER,
  AI_CAN_SEE_PATH,
  AI_CAN_SEE_POINTS,
  AI_CAN_SEE_TITLE,
  AI_CAN_SEE_VIDEO,
} from "@/lib/ai-can-see";
import { SITE_OPEN_GRAPH } from "@/lib/share";

const SITE_URL = "https://tracewayapp.com";
const TITLE = `${AI_CAN_SEE_TITLE} | Traceway`;
const DESCRIPTION =
  "Why Claude, ChatGPT, Cursor and Codex can't fix a production bug from your code alone, and how Traceway lets them see what actually happened.";

export const metadata: Metadata = {
  title: TITLE,
  description: DESCRIPTION,
  alternates: { canonical: AI_CAN_SEE_PATH },
  openGraph: { ...SITE_OPEN_GRAPH, url: AI_CAN_SEE_PATH, title: TITLE, description: DESCRIPTION },
  twitter: {
    card: "summary_large_image",
    title: TITLE,
    description: DESCRIPTION,
    images: SITE_OPEN_GRAPH.images.map((image) => image.url),
  },
};

// The page as an article with its video, so search engines and AI assistants can quote it.
const STRUCTURED_DATA = {
  "@context": "https://schema.org",
  "@graph": [
    {
      "@type": "Article",
      headline: AI_CAN_SEE_TITLE,
      description: DESCRIPTION,
      url: `${SITE_URL}${AI_CAN_SEE_PATH}`,
      publisher: { "@id": `${SITE_URL}/#organization` },
      articleBody: [AI_CAN_SEE_ONE_LINER, ...AI_CAN_SEE_POINTS.map((p) => `${p.title} ${p.body}`)].join("\n\n"),
      video: { "@id": `${SITE_URL}${AI_CAN_SEE_PATH}#video` },
    },
    {
      "@type": "VideoObject",
      "@id": `${SITE_URL}${AI_CAN_SEE_PATH}#video`,
      name: AI_CAN_SEE_TITLE,
      description: AI_CAN_SEE_ONE_LINER,
      thumbnailUrl: `${SITE_URL}${AI_CAN_SEE_VIDEO.poster}`,
      contentUrl: `${SITE_URL}${AI_CAN_SEE_VIDEO.src}`,
      uploadDate: "2026-12-10",
      duration: `PT${AI_CAN_SEE_VIDEO.seconds}S`,
    },
  ],
};

export default function CantMyAiJustDoThisPage() {
  return (
    <main className="relative">
      <script
        type="application/ld+json"
        dangerouslySetInnerHTML={{ __html: JSON.stringify(STRUCTURED_DATA).replace(/</g, "\\u003c") }}
      />

      <section className="hero hero-product relative isolate">
        <AuroraBackground variant="hero" />
        <div className="wrap relative z-10">
          <div className="mx-auto max-w-[760px] text-center">
            <h1>{AI_CAN_SEE_TITLE}</h1>
            <p className="hero-sub mx-auto text-pretty">{AI_CAN_SEE_ONE_LINER}</p>
          </div>
          <div className="mx-auto mt-12 max-w-[1040px]">
            <VideoPlayer src={AI_CAN_SEE_VIDEO.src} poster={AI_CAN_SEE_VIDEO.poster} />
          </div>
        </div>
      </section>

      <div className="band-light">
        <div className="relative">
          <TopShade />
          <BandOrnaments />
          <section className="py-20 md:py-24">
            <ol className="wrap mx-auto grid max-w-[820px] gap-14 md:gap-16">
              {AI_CAN_SEE_POINTS.map((p, i) => (
                <li key={p.title} className="grid gap-3 md:grid-cols-[56px_minmax(0,1fr)] md:gap-6">
                  <span className="font-mono text-[15px] font-semibold text-cobalt md:pt-2">{i + 1}.</span>
                  <div className="min-w-0">
                    <h2 className="text-[26px] leading-tight md:text-[32px]">{p.title}</h2>
                    <p className="mt-4 text-[17px] leading-relaxed text-fg-1 text-pretty md:text-[18px]">{p.body}</p>
                  </div>
                </li>
              ))}
            </ol>
          </section>
        </div>

        <ThreeWays />
        <section className="wrap pb-20 md:pb-24">
          <LightsOnStack />
        </section>
      </div>

      <CobaltCall
        title={
          <>
            AI can fix it. <em>Traceway turns the lights on.</em>
          </>
        }
      />
    </main>
  );
}
