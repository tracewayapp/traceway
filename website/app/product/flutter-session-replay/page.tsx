import type { Metadata } from "next";
import Link from "next/link";
import { ArrowRight, Layers2, Video } from "lucide-react";
import { AuroraBackground } from "@/components/aurora-background";
import { TopShade } from "@/components/band-decor";
import { Eyebrow } from "@/components/eyebrow";
import { SectionHead } from "@/components/section-head";
import { SITE_OPEN_GRAPH } from "@/lib/share";
import { ExampleReplay } from "./example-replay";

const PATH = "/product/flutter-session-replay";
const SDK = "https://docs.tracewayapp.com/client/flutter";
const CAPTURE = SDK + "/session-capture";
const TITLE = "Flutter Session Replay for Mobile and Desktop · Traceway";
const DESCRIPTION =
  "Replay the 30 seconds before a Flutter exception. Compare wireframe and MP4 capture, check platform support and mask sensitive widgets before recordings leave the device.";

export const metadata: Metadata = {
  title: TITLE,
  description: DESCRIPTION,
  alternates: { canonical: PATH },
  openGraph: { ...SITE_OPEN_GRAPH, url: PATH, title: TITLE, description: DESCRIPTION },
  twitter: { card: "summary_large_image", title: TITLE, description: DESCRIPTION, images: SITE_OPEN_GRAPH.images.map((image) => image.url) },
};

export default function FlutterSessionReplayPage() {
  return (
    <main className="relative">
      <section className="hero hero-product relative isolate">
        <AuroraBackground variant="hero" />
        <div className="wrap relative z-10 grid items-center gap-10 lg:grid-cols-[0.85fr_1.15fr] lg:gap-14">
          <div>
            <Eyebrow>Flutter session replay</Eyebrow>
            <h1 className="mt-4">See the last 30 seconds <em>before a Flutter error.</em></h1>
            <p className="hero-sub">
              Recent frames stay on the device. By default, an exception uploads up to 30 seconds of replay.
              Open its Dart stack trace to see what the user tapped and how the screen changed.
            </p>
            <div className="hero-cta-row">
              <Link href={SDK} className="btn btn-accent">
                Set up Flutter replay <ArrowRight size={16} aria-hidden />
              </Link>
              <a href="#capture-modes" className="btn btn-ghost">Compare capture modes</a>
            </div>
          </div>
          <ExampleReplay />
        </div>
      </section>

      <div className="band-light relative">
        <TopShade />
        <section id="capture-modes" className="wrap scroll-mt-20 py-16 md:py-24">
          <SectionHead title={<>Capture the widget tree <em>or record the screen.</em></>} />
          <div className="grid gap-10 border-y border-[color:var(--hair-2)] py-8 md:grid-cols-2 md:gap-12">
            <div>
              <h3 className="flex items-center gap-3"><Layers2 className="text-a2" size={23} aria-hidden /> Wireframe</h3>
              <p className="mt-3 max-w-lg">The default recorder rebuilds the screen from Flutter widgets when they change. Embedded views such as maps appear as placeholders.</p>
              <p className="mt-4 text-sm font-semibold">Android · iOS · macOS · Linux · Windows</p>
            </div>
            <div className="md:border-l md:border-[color:var(--hair-2)] md:pl-12">
              <h3 className="flex items-center gap-3"><Video className="text-a2" size={23} aria-hidden /> MP4 video</h3>
              <p className="mt-3 max-w-lg">Record the app’s pixels with the device’s hardware encoder. Install the <code>traceway_video</code> add-on and register it before starting Traceway.</p>
              <p className="mt-4 text-sm font-semibold">Android · iOS · macOS</p>
            </div>
          </div>
          <div className="mt-5 flex flex-wrap gap-x-8 gap-y-3 text-sm font-medium text-a2">
            <Link href={SDK + "#video-flutter-only"} className="hover:underline">Set up video replay →</Link>
            <Link href={SDK + "#flutter-web"} className="hover:underline">Building for Flutter web? Use the browser SDK →</Link>
          </div>
        </section>

        <section className="wrap grid items-center gap-8 pb-20 md:grid-cols-2 md:gap-12 md:pb-24">
          <div>
            <h2>Choose what <em>stays private.</em></h2>
            <p className="mt-5 max-w-lg">Both modes mask typed input by default. Password fields always stay hidden.
              Wrap a sensitive widget in <code>TracewayMask</code> to hide it in the replay and omit its text from tap records.</p>
            <Link href={CAPTURE} className="mt-5 inline-flex items-center gap-2 text-sm font-medium text-a2 hover:underline">
              Configure capture and masking <ArrowRight size={15} aria-hidden />
            </Link>
          </div>
          <div className="term">
            <div className="border-b border-white/10 px-5 py-3 font-mono text-xs text-fg-2">Dart</div>
            <pre className="overflow-x-auto px-5 py-7 text-sm leading-7 text-fg-0"><code><span className="text-[#a8baff]">TracewayMask</span>{"(\n  mode: TracewayMaskMode.blank(),\n  child: const AccountDetails(),\n)"}</code></pre>
          </div>
        </section>
      </div>

      <section className="band-cobalt">
        <div className="wrap py-16 md:py-24">
          <h2 className="cobalt-title">Replay an error in your own app.</h2>
          <p className="mt-4 max-w-xl text-lg">Connect a Flutter project on Traceway Cloud or point the SDK at your own Traceway server to keep recordings on your infrastructure.</p>
          <div className="mt-7 flex flex-wrap items-center gap-6">
            <Link href={SDK} className="btn cobalt-btn">Flutter quick start <ArrowRight size={16} aria-hidden /></Link>
            <Link href="https://docs.tracewayapp.com/server" className="font-medium underline underline-offset-4">Self-host Traceway</Link>
          </div>
        </div>
      </section>
    </main>
  );
}
