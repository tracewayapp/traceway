import type { Metadata } from "next";
import Image from "next/image";
import Link from "next/link";
import { ArrowRight } from "lucide-react";

import { SectionHead } from "@/components/section-head";
import { FeatureRow } from "@/components/feature-row";
import { FaqList } from "@/components/faq-list";
import { CobaltCall } from "@/components/cobalt-call";
import { RelatedReading } from "@/components/related-reading";
import { AuroraBackground } from "@/components/aurora-background";

export const metadata: Metadata = {
  title: "LLM Tracing for OpenTelemetry | Traceway",
  description:
    "Track LLM costs, tokens and latency by model, conversation and user. Inspect prompts, responses and tool calls from OpenRouter or OpenTelemetry instrumentation.",
};

export default function AiTracingPage() {
  return (
    <main className="relative">
      <section className="hero hero-product relative">
        <AuroraBackground variant="hero" />
        <div className="wrap relative z-10">
          <h1>
            See what every AI call costs <em>and read the conversation behind it.</em>
          </h1>
          <p className="hero-sub">
            Every LLM call arrives with its cost, tokens, latency and full conversation, grouped per
            conversation and per user, from OpenRouter or any OpenTelemetry SDK.
          </p>
          <div className="hero-cta-row">
            <Link href="https://docs.tracewayapp.com/client/openrouter" className="btn btn-accent">
              Get Started <ArrowRight className="h-4 w-4" />
            </Link>
            <Link href="https://cloud.tracewayapp.com/register" className="btn btn-ghost">
              Try Traceway Cloud
            </Link>
          </div>
          <p className="mt-6 font-mono text-[12px] text-fg-3">Replaces Langfuse</p>
          <div className="mt-14">
            <Image
              src="/images/ai-tracing/agent-trace.webp"
              alt="The trace of one support_agent run: input and output guardrails, three claude-sonnet-5-5 calls, the load_skill, search_help_center and execute_code tools with an embedding, a vector search and a rerank under them, and a failed GET 500 inside get_invoice"
              width={1600}
              height={869}
              sizes="(min-width: 1280px) 1184px, 100vw"
              priority
              fetchPriority="high"
              className="h-auto w-full rounded-[12px]"
              style={{ border: "1px solid var(--hair-2)", boxShadow: "0 24px 80px rgba(0, 0, 0, 0.45)" }}
            />
          </div>
        </div>
      </section>

      {/* Cost */}
      {/* WHITE BAND: feature sections render on white */}
      <div className="band-light">
        <section className="wrap">
          <FeatureRow
            title={
              <>
                Every call carries its own price, <em>split into input and output.</em>
              </>
            }
            description="Add it up per agent and over time, and catch a spike before the invoice does."
            bullets={[
              "Input and output cost per call",
              "Totals per agent",
              "Cached and reasoning tokens counted",
              "Alert when one call costs too much",
            ]}
            image={{ src: "/images/ai-traces-cost.png", alt: "AI cost dashboard" }}
          />
        </section>

        {/* Conversation */}
        <section className="wrap">
          <FeatureRow
            reverse
            title={
              <>
                Read any conversation as a chat, <em>with every tool call inline.</em>
              </>
            }
            description="You see the exact prompt, the full response and each tool call's arguments and result."
            bullets={[
              "Prompt and completion as a chat",
              "Tool calls with their results",
              "Each agent under its own name",
              "Raw JSON one click away",
            ]}
            image={{ src: "/images/ai-conversation-detail.png", alt: "Conversation replay with tool calls", width: 2880, height: 1888 }}
          />
        </section>

        {/* Conversations & users */}
        <section className="wrap">
          <FeatureRow
            title={
              <>
                Calls group into conversations, <em>and conversations roll up per user.</em>
              </>
            }
            description="Anything above the 95th percentile in cost or length is highlighted for you."
            bullets={[
              "Turns, cost and tools per conversation",
              "Median length and cost per user",
              "Filter by user, model or tool",
              "Outliers above P95 highlighted",
            ]}
            image={{ src: "/images/ai-conversations.png", alt: "AI conversations analytics", width: 2880, height: 1888 }}
          />
        </section>

        {/* Content flags */}
        <section className="wrap">
          <FeatureRow
            reverse
            title={
              <>
                Traceway flags a conversation <em>the moment a listed word shows up.</em>
              </>
            }
            description="Prompts and completions are checked on arrival against profanity in seven languages and your own terms."
            bullets={[
              "English, German, Spanish, French, Italian, Portuguese, Serbian",
              "Your own terms per project",
              "Filter to flagged conversations",
              "Alerts on flagged content and cost",
            ]}
            image={{ src: "/images/ai-flagged-terms.png", alt: "Flagged term configuration", width: 2880, height: 1888 }}
          />
        </section>

        {/* Performance */}
        <section className="wrap">
          <FeatureRow
            title={
              <>
                Find the slow agent <em>from its median and its 95th percentile.</em>
              </>
            }
            description="Open an agent to see every call it made, with its model, provider, tokens and duration."
            bullets={[
              "Median and P95 per agent",
              "Every call behind the numbers",
              "Model and provider per call",
            ]}
            image={{ src: "/images/ai-traces-latency.png", alt: "AI latency dashboard" }}
          />
        </section>

        {/* Zero code */}
        <section className="wrap py-16 text-center">
          <div className="max-w-3xl mx-auto flex flex-col items-center gap-5">
            <h2>
              On OpenRouter, you turn it on <em>without changing a line of code.</em>
            </h2>
            <p style={{ color: "var(--fg-1)", fontSize: 17 }}>
              Point OpenRouter&apos;s Observability at Traceway, or send OpenTelemetry spans with{" "}
              <code>gen_ai.*</code> or OpenInference attributes.
            </p>
            <div className="flex flex-wrap items-center justify-center gap-10 pt-5 opacity-80">
              <Image
                src="/images/frameworks/openrouter.png"
                alt="OpenRouter"
                width={40}
                height={40}
                className="h-8 w-auto opacity-80 hover:opacity-100 transition-all"
              />
              <Image
                src="/images/frameworks/openinference.png"
                alt="OpenInference"
                width={256}
                height={256}
                className="h-8 w-auto opacity-80 hover:opacity-100 transition-all"
              />
              <Image
                src="/images/frameworks/otel.png"
                alt="OpenTelemetry"
                width={40}
                height={40}
                className="h-8 w-auto opacity-80 hover:opacity-100 transition-all"
              />
            </div>
          </div>
        </section>
      </div>

      <RelatedReading slugs={["auto-fix-loop", "mcp-server", "traceway-2-0"]} />

      <CobaltCall docsHref="https://docs.tracewayapp.com/client/openrouter" />


      <section className="wrap pt-10 pb-24">
        <div className="max-w-3xl mx-auto">
          <SectionHead align="center" title="Questions about AI tracing" />
          <div className="mt-4">
            <FaqList
              structuredData
              items={[
                {
                  q: "Why do I need AI observability?",
                  a: "AI API calls are expensive and unpredictable. One prompt with a large context can cost far more than the average call, and without tracing you only find out from the invoice. AI tracing shows the cost, tokens, latency and conversation of every call.",
                },
                {
                  q: "Which AI providers are supported?",
                  a: (
                    <>
                      <p>
                        Any provider or gateway that exports OTLP traces with{" "}
                        <code>gen_ai.*</code> semantic convention attributes.
                      </p>
                      <p>
                        OpenRouter sends them for you once you turn on
                        Observability in its settings. For any other provider,
                        instrument the calls with an OpenTelemetry SDK and send
                        them to Traceway.
                      </p>
                    </>
                  ),
                },
                {
                  q: "Is the conversation content stored securely?",
                  a: "Conversation content (prompts and completions) is stored separately from trace metadata in object storage (S3 or local filesystem). If you're self-hosting, the data never leaves your infrastructure. OpenRouter also offers a Privacy Mode that excludes conversation content entirely, sending only metadata like model, tokens, and costs.",
                },
                {
                  q: "How does this work with OpenRouter?",
                  a: "OpenRouter has a built-in Observability feature that broadcasts OTLP traces for every LLM call. You add Traceway as an 'OpenTelemetry Collector' destination in your OpenRouter settings with your Traceway endpoint and project token. You change no code.",
                },
                {
                  q: "How does per-user cost and conversation tracking work?",
                  a: (
                    <>
                      <p>
                        Traceway keys per-customer analytics on the{" "}
                        <code>user.id</code> span attribute (with OpenRouter,
                        just pass the <code>user</code> field in your requests).
                        Set it to a stable identifier for the end user of your
                        product: your internal account id, a tenant id, or an
                        email. The same user must carry the same value across
                        all their conversations.
                      </p>
                      <p>
                        Never put session ids or random values there, because
                        that is what the conversation id is for. With a stable id, the
                        Users view shows conversation count, median conversation
                        length, and cost per conversation for every customer.
                        If PII must stay out of telemetry, use an internal id or
                        a hash; the analytics only need stability.
                      </p>
                    </>
                  ),
                },
                {
                  q: "Can I find conversations containing specific words, like profanity?",
                  a: "Yes. Traceway scans every prompt and completion at ingestion against built-in profanity lists (seven languages) plus custom terms you configure per project. Matches are stored on the call, so you can filter and search flagged conversations, and an alert rule can tell you the moment one appears.",
                },
                {
                  q: "Can I track costs across multiple models?",
                  a: (
                    <>
                      <p>
                        Yes. AI traces capture the specific model used for each
                        call (e.g., <code>openai/gpt-4-turbo</code>,{" "}
                        <code>anthropic/claude-3-opus</code>).
                      </p>
                      <p>
                        Filter conversations by model to compare what each one
                        costs you.
                      </p>
                    </>
                  ),
                },
              ]}
            />
          </div>
        </div>
      </section>
    </main>
  );
}
