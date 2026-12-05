import type { Metadata } from "next";
import Link from "next/link";
import { ArrowRight } from "lucide-react";
import { AuroraBackground } from "@/components/aurora-background";
import { FeatureRow } from "@/components/feature-row";

const FLUTTER_DOCS = "https://docs.tracewayapp.com/client/flutter";
const CAPTURE_GUIDE = FLUTTER_DOCS + "/session-capture";

export const metadata: Metadata = {
  title: "Flutter Session Replay for Mobile and Desktop | Traceway",
  description:
    "Replay the moments before a Flutter error with on-device wireframe capture or optional MP4 video. Mask sensitive widgets and self-host your recordings.",
};

export default function FlutterSessionReplayPage() {
  return (
    <main>
      <section className="hero hero-product relative">
        <AuroraBackground variant="hero" />
        <div className="wrap relative z-10">
          <h1>Flutter <em>session replay.</em></h1>
          <p className="hero-sub">
            See the screen and taps that led to a Flutter exception alongside its
            Dart stack trace. The SDK keeps recent frames on the device. By default,
            an exception triggers an upload of up to 30 seconds of replay.
          </p>
          <div className="hero-cta-row">
            <Link href={FLUTTER_DOCS} className="btn btn-accent">
              Set up the Flutter SDK <ArrowRight className="h-4 w-4" />
            </Link>
            <Link href={CAPTURE_GUIDE} className="btn btn-ghost">
              Configure session capture
            </Link>
          </div>
        </div>
      </section>

      <div className="band-light">
        <section className="wrap py-16">
          <FeatureRow
            title="Wireframe or video?"
            description={
              <>
                Wireframe replay is the default on Android, iOS, macOS, Linux and
                Windows. It reconstructs the screen from the widget tree when the
                screen changes. Platform views such as maps appear as placeholders.
                <span className="mt-4 block">
                  For MP4 video on Android, iOS or macOS, install the{" "}
                  <code>traceway_video</code> add-on and register the hardware
                  encoder before starting the SDK.
                </span>
              </>
            }
            cta={
              <div className="flex flex-wrap gap-x-6 gap-y-3">
                <Link href={FLUTTER_DOCS + "#video-flutter-only"} className="text-a2 hover:underline">
                  Set up video replay →
                </Link>
                <Link href={FLUTTER_DOCS + "#flutter-web"} className="text-a2 hover:underline">
                  Set up the browser SDK for Flutter web →
                </Link>
              </div>
            }
            image={{
              src: "/blog/flutter-session-replay/img1.webp",
              alt: "A Flutter benchmark exception with its Dart stack trace and a recording of the test app",
              width: 1400,
              height: 989,
            }}
          />
        </section>

        <section className="wrap grid gap-10 pb-20 md:grid-cols-2">
          <div>
            <h2>What leaves the device?</h2>
            <p className="muted mt-4">
              Typed text is masked by default, and password fields stay masked.
              Wrap a sensitive widget in <code>TracewayMask</code> to hide it in
              both modes. The error clip travels with recent breadcrumbs such as
              taps, navigation and requests. Collection rules let you choose other
              events that should upload a recording.
            </p>
            <Link href={CAPTURE_GUIDE} className="mt-4 inline-block text-a2 hover:underline">Configure masks and upload rules →</Link>
          </div>
          <div>
            <h2>Where are recordings stored?</h2>
            <p className="muted mt-4">
              Run Traceway on your own infrastructure and set the Flutter SDK’s{" "}
              <code>baseUrl</code> to your instance. Use a Flutter project token
              from that instance. For Traceway Cloud, the project token is enough.
            </p>
            <Link href="https://docs.tracewayapp.com/server" className="mt-4 inline-block text-a2 hover:underline">Self-host Traceway →</Link>
          </div>
        </section>
      </div>
    </main>
  );
}
