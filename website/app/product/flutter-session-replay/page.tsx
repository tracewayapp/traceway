import type { Metadata } from "next";
import Image from "next/image";
import Link from "next/link";
import { ArrowUpRight } from "lucide-react";
import { AuroraBackground } from "@/components/aurora-background";
import { BandOrnaments, TopShade } from "@/components/band-decor";
import { FinalCTA } from "@/components/final-cta";
import { FlutterReplayShowcase } from "@/components/flutter-replay-showcase";
import { SITE_OPEN_GRAPH } from "@/lib/share";

const PATH = "/product/flutter-session-replay";
const SDK = "https://docs.tracewayapp.com/client/flutter";
const CAPTURE = SDK + "/session-capture";
const TITLE = "Flutter Session Replay for Mobile and Desktop · Traceway";
const DESCRIPTION =
  "Watch the mobile session beside a Flutter stack trace. Compare wireframe and MP4 capture, check supported platforms and see how to mask private widgets on the device.";

export const metadata: Metadata = {
  title: TITLE,
  description: DESCRIPTION,
  alternates: { canonical: PATH },
  openGraph: { ...SITE_OPEN_GRAPH, url: PATH, title: TITLE, description: DESCRIPTION },
  twitter: {
    card: "summary_large_image",
    title: TITLE,
    description: DESCRIPTION,
    images: SITE_OPEN_GRAPH.images.map((image) => image.url),
  },
};

const modes = [
  {
    name: "Wireframe",
    platforms: "Android, iOS, macOS, Linux and Windows",
    detail:
      "The default Flutter recorder rebuilds the screen from the widget tree as it changes. Embedded maps and web views appear as placeholders.",
    link: "Set up wireframe replay",
    href: CAPTURE + "#step-1-turn-on-replay-and-set-the-limits-in-the-app",
  },
  {
    name: "MP4 video",
    platforms: "Android, iOS and macOS",
    detail: (
      <>
        Capture the app’s pixels with the device’s hardware encoder. Add <code>traceway_video</code> and
        register it before starting Traceway.
      </>
    ),
    link: "Install the video encoder",
    href: SDK + "#video-flutter-only",
  },
  {
    name: "Flutter web",
    platforms: "Browsers",
    detail: (
      <>
        Add the browser SDK to <code>web/index.html</code> with a browser project token. It records the
        surrounding DOM and has limited visibility inside a Flutter canvas.
      </>
    ),
    link: "Set up the browser SDK",
    href: "https://docs.tracewayapp.com/client/js-sdk#via-cdn",
  },
];

export default function FlutterSessionReplayPage() {
  return (
    <main>
      <section className="hero relative isolate">
        <AuroraBackground variant="hero" />
        <div className="wrap relative z-10 grid items-end gap-7 md:grid-cols-[1.65fr_1fr] md:gap-16">
          <h1 className="text-[clamp(38px,4.5vw,64px)] leading-[1.04]">
            Flutter session replay. <em className="block">Press play on the crash.</em>
          </h1>
          <div className="md:pb-1">
            <p className="max-w-md text-pretty text-[17px] leading-relaxed">
              Recent frames stay on the device. By default, an exception uploads up to 30 seconds of replay
              alongside its Dart stack trace.
            </p>
            <div className="mt-6 flex flex-wrap items-center gap-x-6 gap-y-4">
              <a
                href={SDK + "#installation"}
                target="_blank"
                rel="noopener noreferrer"
                className="btn btn-primary"
              >
                Set up Flutter replay <ArrowUpRight size={16} aria-hidden />
              </a>
              <a
                href="#capture-modes"
                className="font-mono text-[13px] text-fg-1 underline decoration-[var(--hair-2)] underline-offset-4"
              >
                Compare capture modes
              </a>
            </div>
          </div>
        </div>
      </section>

      <FlutterReplayShowcase />

      <div className="band-light relative">
        <TopShade />
        <BandOrnaments />
        <section className="wrap py-16 md:py-24">
          <h2 className="max-w-[22ch]">
            Keep the interaction. <em>Mask the private fields.</em>
          </h2>
          <div className="mt-10 grid items-center gap-8 lg:grid-cols-[7fr_3fr] lg:gap-14">
            <figure className="min-w-0">
              <div className="grid grid-cols-2 gap-3 pb-3 font-mono text-xs text-fg-2">
                <span>App screen</span>
                <span>Video replay</span>
              </div>
              <Image
                src="/blog/flutter-session-replay/img3.webp"
                alt="The same Flutter screen twice. The buttons stay visible in the replay while the event log below them is pixelated."
                width={1400}
                height={544}
                className="block h-auto w-full rounded-[10px] border border-hair shadow-lg"
              />
              <figcaption className="mt-4 text-sm text-fg-2">
                From the original{" "}
                <Link href="/blog/flutter-session-replay" className="text-a2 hover:underline">
                  Flutter 1.x video experiment
                </Link>
              </figcaption>
            </figure>
            <div className="space-y-6">
              <div>
                <h3 className="text-base">Typed input</h3>
                <p className="mt-1 text-fg-2">
                  Both modes mask what users type by default. Password fields always stay hidden.
                </p>
              </div>
              <div>
                <h3 className="text-base">Private widgets</h3>
                <p className="mt-1 text-fg-2">
                  Wrap an account number, an image or a whole panel in <code>TracewayMask</code> to blur it or
                  blank it out.
                </p>
              </div>
              <a
                href={CAPTURE + "#mark-widgets-with-a-mask"}
                target="_blank"
                rel="noopener noreferrer"
                className="inline-flex items-center gap-2 text-sm font-medium text-a2 hover:underline"
              >
                Configure masks <ArrowUpRight size={15} aria-hidden />
              </a>
            </div>
          </div>
        </section>

        <section id="capture-modes" className="wrap scroll-mt-24 pb-16 md:pb-24">
          <h2 className="max-w-[24ch]">
            Choose a recorder <em>for the platforms you ship.</em>
          </h2>
          <dl className="mt-8 border-b border-hair md:mt-12">
            {modes.map(({ name, platforms, detail, href, link }) => (
              <div
                key={name}
                className="grid gap-x-8 gap-y-2 border-t border-hair py-6 md:grid-cols-[8rem_minmax(0,1fr)_12rem] md:py-7 lg:grid-cols-[12rem_minmax(0,1fr)_12rem]"
              >
                <dt className="pt-1 font-mono text-[13px] uppercase tracking-wide text-fg-2">{name}</dt>
                <dd>
                  <span className="block text-[22px] font-semibold leading-tight tracking-tight text-fg-0 md:text-[28px]">
                    {platforms}
                  </span>
                  <span className="mt-2 block max-w-[65ch] text-sm leading-relaxed text-fg-2">{detail}</span>
                </dd>
                <dd className="md:pt-2 md:text-right">
                  <a
                    href={href}
                    target="_blank"
                    rel="noopener noreferrer"
                    className="inline-flex items-center gap-1 text-sm text-a2 hover:underline"
                  >
                    {link} <ArrowUpRight size={14} aria-hidden />
                  </a>
                </dd>
              </div>
            ))}
          </dl>
        </section>
      </div>

      <FinalCTA
        title={
          <>
            Open your next Flutter exception <em>with the replay attached.</em>
          </>
        }
        description="Use a Flutter project on Traceway Cloud or point the SDK at your own Traceway server."
        primary={{ label: "Flutter quick start", href: SDK, external: true }}
        secondary={{
          label: "Self-host Traceway",
          href: "https://docs.tracewayapp.com/server/all-in-one#quick-start",
          external: true,
        }}
      />
    </main>
  );
}
