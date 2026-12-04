import Link from "next/link";
import Image from "next/image";
import type { Metadata } from "next";
import { ArrowRight, Monitor } from "lucide-react";
import { Chip } from "@/components/chip";
import { SectionHead } from "@/components/section-head";
import { FeatureRow } from "@/components/feature-row";
import { FaqList } from "@/components/faq-list";
import { CobaltCall } from "@/components/cobalt-call";
import { AuroraBackground } from "@/components/aurora-background";

export const metadata: Metadata = {
  title: "Real User Monitoring · Traceway",
  description:
    "Real user monitoring for web, iOS and Android: Web Vitals from every visit, session replay recorded by triggers you write, mobile crashes, ANRs and app hangs with symbolicated stack traces. Built on OpenTelemetry.",
  alternates: { canonical: "https://tracewayapp.com/product/rum" },
};

function Shot({ src, alt, width, height }: { src: string; alt: string; width: number; height: number }) {
  return (
    <div
      className="rounded-[12px] overflow-hidden bg-white"
      style={{ border: "1px solid var(--hair)", boxShadow: "0 16px 48px rgba(15, 23, 42, 0.14)" }}
    >
      <Image src={src} alt={alt} width={width} height={height} className="w-full h-auto block" />
    </div>
  );
}

function Partial({ src, alt, width, height, max = 600 }: { src: string; alt: string; width: number; height: number; max?: number }) {
  return (
    <div className="flex items-center justify-center p-4 md:p-7">
      <Image
        src={src}
        alt={alt}
        width={width}
        height={height}
        className="w-full h-auto rounded-[10px]"
        style={{ maxWidth: max, border: "1px solid var(--hair)", boxShadow: "0 16px 48px rgba(0, 0, 0, 0.25)" }}
      />
    </div>
  );
}

export default function RumPage() {
  return (
    <main className="relative">
      <section className="hero hero-product relative">
        <AuroraBackground variant="hero" />
        <div className="wrap relative z-10">
          <div className="lg:flex lg:items-center lg:gap-14">
            <div className="shrink-0 lg:w-[42%]">
              <Chip>
                <Monitor className="h-3 w-3 inline mr-1" />
                Real User Monitoring
              </Chip>
              <h1 className="mt-6">
                Measure every visit <em>and record only the broken ones.</em>
              </h1>
              <p className="hero-sub">
                Browsers and apps keep the last minutes on the device. A trigger you write decides what gets uploaded.
              </p>
              <div className="hero-cta-row">
                <Link href="https://docs.tracewayapp.com/learn/rum" className="btn btn-accent">
                  Get Started <ArrowRight className="h-4 w-4" />
                </Link>
                <Link href="https://cloud.tracewayapp.com/register" className="btn btn-ghost">
                  Try Traceway Cloud
                </Link>
              </div>
              <p className="mt-6 font-mono text-[12px] text-fg-3">Replaces SpeedCurve · LogRocket · PostHog · Sentry</p>
            </div>
            <div className="mt-12 lg:mt-0 lg:flex-1">
              <Image
                src="/images/rum-sessions-triggers.png"
                alt="Sessions list filtered to one recording rule: five sessions, each tagged with the trigger that recorded it"
                width={2880}
                height={1620}
                priority
                className="w-full h-auto rounded-[12px]"
                style={{ border: "1px solid var(--hair-2)", boxShadow: "0 24px 80px rgba(0, 0, 0, 0.45)" }}
              />
            </div>
          </div>
        </div>
      </section>

      <div className="band-light">
        <section id="triggers" className="wrap py-20 scroll-mt-24">
          <SectionHead
            eyebrow="Recording triggers"
            title={
              <>
                Describe a bad session once, <em>and the app records it every time it happens.</em>
              </>
            }
            description="A trigger can match clicks, page changes, log lines, failed requests or a frozen page, and it runs on the device."
          />
          <div className="max-w-5xl mx-auto">
            <div className="md:flex md:items-start">
              <div className="relative z-0 md:mt-24 md:w-[52%]">
                <Shot
                  src="/images/rum-trigger-sequence.png"
                  alt="Recording trigger with two steps: a click on #pay, then a navigation to /cart within 30 seconds"
                  width={1354}
                  height={1180}
                />
              </div>
              <div className="relative z-10 mt-6 md:-ml-[10%] md:mt-0 md:w-[58%]">
                <Shot
                  src="/images/rum-trigger-log.png"
                  alt="Log line trigger: capture for 30 minutes when payment failed is logged at error level"
                  width={1422}
                  height={556}
                />
              </div>
            </div>
            <div className="relative z-20 mt-6 md:mx-auto md:-mt-16 md:w-[72%]">
              <Shot
                src="/images/rum-trigger-templates.png"
                alt="Trigger templates: error clip, failed requests, log line, error log burst, frozen page, slow route change, custom event"
                width={1422}
                height={224}
              />
            </div>
          </div>
        </section>

        <section id="sessions" className="wrap scroll-mt-24">
          <FeatureRow
            reverse
            eyebrow="Sessions"
            title={
              <>
                Each recording shows <em>which trigger started it.</em>
              </>
            }
            description="The session keeps the trigger and the exact steps that matched, so you can filter by them later."
            bullets={["Filter sessions by trigger", "Filter by the rule behind it", "Steps kept as they fired"]}
          >
            <Partial
              src="/images/rum-session-reason.png"
              alt="Recording triggers card of a session: Pay clicked, then back to the cart, with its steps click(#pay) then navigation(/cart)"
              width={1216}
              height={248}
              max={600}
            />
          </FeatureRow>
        </section>

        <section id="replay" className="wrap py-20 scroll-mt-24">
          <SectionHead
            eyebrow="Replay"
            title={
              <>
                See what the user did <em>in the minutes before it went wrong.</em>
              </>
            }
            description="You get the replay, console output, clicks and requests from before the trigger fired."
          />
          <div className="max-w-5xl mx-auto">
            <Shot
              src="/images/rum-session-replay.png"
              alt="Session replay of the Northwind checkout at the moment Pay was clicked, the typed email and card number masked"
              width={2128}
              height={1228}
            />
            <div className="mt-6 overflow-hidden rounded-[10px]" style={{ border: "1px solid var(--hair)" }}>
              <Image
                src="/images/rum-session-context.png"
                alt="Session context of the same visit: the ERROR log payment failed: card_declined (order 10482) at 7.5 seconds, and 10 actions"
                width={2128}
                height={470}
                className="w-full h-auto block"
              />
            </div>
          </div>
        </section>

        <section id="capture" className="wrap scroll-mt-24">
          <FeatureRow
            eyebrow="Support cases"
            title={
              <>
                Record only the customer <em>who is stuck.</em>
              </>
            }
            description="Pick a user, a device or a session. The next time it checks in, it uploads the last 10 minutes and keeps recording."
            bullets={["One user, device or session", "From 1 minute to 24 hours", "Replay if you want it"]}
          >
            <Partial
              src="/images/rum-capture-dialog.png"
              alt="New Capture dialog targeting one device for an hour, including the last 10 minutes and session replay"
              width={896}
              height={1408}
            />
          </FeatureRow>
        </section>

        <section id="mobile" className="wrap py-20 scroll-mt-24">
          <SectionHead
            eyebrow="Mobile"
            title={
              <>
                Crashes from web, iOS and Android <em>land in the same issue list.</em>
              </>
            }
            description="ANRs, app hangs, native crashes and watchdog kills are grouped by the frames in your own code."
          />
          <div className="max-w-5xl mx-auto">
            <Shot
              src="/images/rum-issues-every-platform.png"
              alt="Organization issues: a browser TypeError, an Android ANR, a native crash and a Kotlin exception, an iOS app hang and a watchdog termination"
              width={2764}
              height={908}
            />
          </div>
        </section>

        <section id="symbolication" className="wrap scroll-mt-24">
          <FeatureRow
            reverse
            eyebrow="Symbolication"
            title={
              <>
                Upload your mapping files <em>and crashes point at your own code.</em>
              </>
            }
            description="Do it once per build, and every crash from that build shows your file names and line numbers."
            bullets={["R8 and ProGuard mappings", "dSYMs for iOS", "Dart symbols for Flutter", "Source maps for the web"]}
            cta={
              <Link href="/product/symbolication" className="btn btn-ghost">
                How symbolication works <ArrowRight className="h-4 w-4" />
              </Link>
            }
          >
            <Partial
              src="/images/rum-android-deobfuscated.png"
              alt="Android stack trace deobfuscated with an R8 mapping: CardTokenizer.kt line 33, PaymentSheet.kt line 93, CheckoutActivity.kt line 149"
              width={1568}
              height={688}
              max={640}
            />
          </FeatureRow>
        </section>

        <section id="app-hangs" className="wrap scroll-mt-24">
          <FeatureRow
            eyebrow="App hangs"
            title={
              <>
                An app hang shows <em>how long the app froze and on which screen.</em>
              </>
            }
            description="It also tells you whether the app was killed and which screen the user came from."
            bullets={["Fatal or recovered", "The screen and the one before", "Time spent on that screen"]}
          >
            <Partial
              src="/images/rum-ios-app-hang.png"
              alt="iOS app hang: main thread blocked for 4.7 seconds, fatal, on CartViewController after ProductViewController"
              width={1400}
              height={460}
              max={640}
            />
          </FeatureRow>
        </section>

        <section id="speed" className="wrap py-20 scroll-mt-24">
          <SectionHead
            eyebrow="Web Vitals"
            title={
              <>
                Web Vitals are measured <em>on every single visit.</em>
              </>
            }
            description="Each browser sums its own Web Vitals into one small histogram, so storage follows pages and releases, not visitors."
          />
          <div className="max-w-5xl mx-auto">
            <Shot
              src="/images/rum-web-vitals.png"
              alt="Web Performance dashboard: LCP, INP and CLS at p75 and p95, and the share of good, needs improvement and poor visits for each"
              width={2288}
              height={1240}
            />
            <div className="mt-6 flex flex-wrap gap-x-8 gap-y-3 text-[15px]">
              <Link href="https://docs.tracewayapp.com/learn/client-metrics" className="text-[color:var(--a2)] hover:underline">
                Release regression alerts →
              </Link>
              <Link href="/product/slos" className="text-[color:var(--a2)] hover:underline">
                Frontend SLOs →
              </Link>
            </div>
          </div>
        </section>

        <section id="remote-config" className="wrap pb-20 scroll-mt-24">
          <FeatureRow
            reverse
            eyebrow="Data collection"
            title={
              <>
                Change what the SDK collects <em>without shipping a new release.</em>
              </>
            }
            description="You can buffer, stream or switch off each signal for one release, one browser or a share of your users."
            bullets={["Picked up within 5 minutes", "Never more than your code allows", "Preview what one user gets"]}
            cta={
              <Link href="https://docs.tracewayapp.com/learn/remote-config" className="btn btn-ghost">
                How remote settings work <ArrowRight className="h-4 w-4" />
              </Link>
            }
          >
            <Partial
              src="/images/rum-signals.png"
              alt="Rule Release 3.14.0: stream everything, its Signals tab set to stream errors, network, console, clicks and replay, buffer long tasks and turn resource timing off"
              width={1520}
              height={1330}
              max={600}
            />
          </FeatureRow>
        </section>
      </div>

      <CobaltCall
        title="See it running on your own app."
        docsHref="https://docs.tracewayapp.com/learn/rum"
      />

      <section className="wrap pt-20 pb-24">
        <div className="max-w-3xl mx-auto">
          <SectionHead align="center" eyebrow="FAQ" title="Questions about real user monitoring" />
          <FaqList
            items={[
              {
                q: "Do you record every session?",
                a: "No. Every visit is measured for speed and errors. Replay and the detailed history stay on the device until an error, a trigger or a capture asks for them. You can still stream full replay for a group of users.",
              },
              {
                q: "Which platforms does it cover?",
                a: "Browsers, iOS, Android, Flutter and React Native. Triggers, captures and remote settings work on all of them.",
              },
              {
                q: "Will it slow my site or app down?",
                a: "Timings are added to a running total on the device and sent as one small payload. The replay recorder is not loaded when replay is off.",
              },
              {
                q: "What about my users' privacy?",
                a: "Speed numbers carry no user, session or device id. Replay masks typed input by default, and a visit with no problems uploads no replay.",
              },
              {
                q: "Is it OpenTelemetry?",
                a: "Yes. The SDKs send OpenTelemetry logs, traces and metrics, and take their settings over OpAMP. A slow click can be followed into your backend traces.",
              },
              {
                q: "Can I run it myself?",
                a: "Yes. Traceway is MIT-licensed, and RUM works the same on your own server as on Traceway Cloud.",
              },
            ]}
          />
        </div>
      </section>
    </main>
  );
}
