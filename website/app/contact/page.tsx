"use client";

import { useState, FormEvent } from "react";
import { ArrowRight, ChevronDown } from "lucide-react";
import Link from "next/link";
import { AuroraBackground } from "@/components/aurora-background";
import { TopShade } from "@/components/band-decor";
import { FaqList } from "@/components/faq-list";
import { SectionHead } from "@/components/section-head";
import { CancelReceipt } from "@/components/proposals/contact/cancel-receipt";
import { ContactCloudOrServer } from "@/components/proposals/contact/cloud-or-server";
import { getCalendlyUrl, hasCalendly } from "@/lib/calendly";
import { withReferral } from "@/lib/referral";
import { servicesPricing } from "@/lib/services-pricing";

const COMPANY_SIZES = [
  "Just me",
  "2 – 10",
  "11 – 50",
  "51 – 200",
  "201 – 500",
  "500+",
];

const REGISTER_URL = "https://cloud.tracewayapp.com/register";

export default function Contact() {
  const [firstName, setFirstName] = useState("");
  const [lastName, setLastName] = useState("");
  const [email, setEmail] = useState("");
  const [companySize, setCompanySize] = useState("");
  const [submitting, setSubmitting] = useState(false);

  async function handleSubmit(e: FormEvent) {
    e.preventDefault();
    setSubmitting(true);

    const trimmed = email.trim();
    const payload = {
      firstName: firstName.trim(),
      lastName: lastName.trim(),
      email: trimmed,
      companySize,
    };

    try {
      await fetch("/api/contact", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(payload),
      });
    } catch {
      // Don't block the user if the notification fails. They still get to sign up.
    }

    // If NEXT_PUBLIC_CALENDLY_URL is set, send the user to Calendly with
    // their name + email pre-filled so they can book a 30-minute call.
    // Otherwise fall back to the cloud register page with email pre-filled.
    let url: string;
    if (hasCalendly) {
      const fullName = `${payload.firstName} ${payload.lastName}`.trim();
      url = getCalendlyUrl({
        email: trimmed || undefined,
        name: fullName || undefined,
      });
    } else {
      url = trimmed
        ? `${REGISTER_URL}?email=${encodeURIComponent(trimmed)}`
        : REGISTER_URL;
    }
    window.location.href = withReferral(url);
  }

  const inputStyle: React.CSSProperties = {
    background: "color-mix(in oklab, var(--ink-0) 60%, transparent)",
    border: "1px solid var(--hair-2)",
    color: "var(--fg-0)",
    fontFamily: "var(--font-mono)",
  };

  const labelStyle: React.CSSProperties = {
    color: "var(--fg-0)",
    fontFamily: "var(--font-display)",
  };

  const helperStyle: React.CSSProperties = {
    color: "var(--fg-3)",
    fontFamily: "var(--font-mono)",
  };

  return (
    <main className="relative">
      <section
        data-proposal="contact-hero"
        data-code="C01"
        data-title="Black call band"
        className="hero relative isolate"
      >
        <AuroraBackground variant="hero" />
        <div className="wrap relative z-10 pt-10 pb-8 md:pt-16 md:pb-12">
          <h1
            style={{
              fontSize: "clamp(44px, 6.4vw, 96px)",
              lineHeight: 1,
              letterSpacing: "-0.04em",
              fontWeight: 700,
              maxWidth: "14ch",
            }}
          >
            Talk to the people <em>who build Traceway.</em>
          </h1>
          <p className="hero-sub max-w-xl text-pretty">
            Bring your stack to a 30-minute call. We show you the parts of
            Traceway you would use and which tools they replace.
          </p>
          <a
            href={servicesPricing.bookingUrl}
            target="_blank"
            rel="noopener noreferrer"
            className="btn btn-accent mt-10"
            style={{ fontSize: 16, padding: "16px 24px" }}
          >
            Book a 30-minute call <ArrowRight className="h-4 w-4" />
          </a>
          <div className="mt-14 grid gap-8 sm:grid-cols-3">
            {[
              {
                label: "Start on Cloud",
                text: "cloud.tracewayapp.com",
                href: REGISTER_URL,
              },
              {
                label: "See pricing",
                text: "Starter, Premium and Enterprise",
                href: "/cloud",
              },
              {
                label: "Write to us",
                text: "Use the form below",
                href: "#contact-form",
              },
            ].map((l) => (
              <a
                key={l.label}
                href={l.href}
                className="group block"
                {...(l.href.startsWith("http")
                  ? { target: "_blank", rel: "noopener noreferrer" }
                  : {})}
              >
                <span className="block text-sm font-semibold text-fg-0">
                  {l.label}
                </span>
                <span className="mt-1 block break-words text-base text-fg-2 group-hover:underline">
                  {l.text}
                </span>
              </a>
            ))}
          </div>
        </div>
      </section>

      <CancelReceipt />

      <div className="band-light">
        <div className="relative">
          <TopShade />
          <ContactCloudOrServer />
        </div>
      </div>

      <section
        data-proposal="contact-faq"
        data-code="SITE"
        data-title="Questions about the call"
        className="wrap pt-20 pb-24"
      >
        <div className="mx-auto max-w-3xl">
          <SectionHead align="center" title="Questions about the call" />
          <div className="mt-4">
            <FaqList
              structuredData
              items={[
                {
                  q: "Who will I talk to?",
                  a: "You talk to someone from the team that builds Traceway.",
                },
                {
                  q: "What happens on the call?",
                  a: "We spend 30 minutes on your stack and show you the parts of Traceway you would use. If you want help rolling it out, you leave with a quote.",
                },
                {
                  q: "Can you help us move off the tools we use today?",
                  a: "Yes. Consulting covers an architecture review, a rollout plan and hands-on help, as one project of 30 to 60 days.",
                },
                {
                  q: "Do I need a call to start?",
                  a: "No. Get started on Traceway Cloud, and your coding agent can set it up with our AI skills.",
                },
              ]}
            />
          </div>
        </div>
      </section>
      <section
        id="contact-form"
        data-proposal="contact-form"
        data-code="NEW"
        data-title="The form, lower down"
        className="wrap scroll-mt-20 pb-28"
      >
        <div className="grid items-start gap-12 lg:grid-cols-[minmax(0,10fr)_minmax(0,11fr)] lg:gap-14">
          <div className="min-w-0 lg:pt-4">
            <h2>
              Rather write to us? <em>Leave your details.</em>
            </h2>
            <p className="muted mt-4 max-w-[440px] text-pretty">
              {hasCalendly
                ? "Tell us who you are and pick a time for a 30-minute call on the next page."
                : "Tell us who you are and we take you to sign-up with your email filled in."}
            </p>
          </div>
          <div className="min-w-0">
            <form
              onSubmit={handleSubmit}
              className="rounded-[14px] p-6 md:p-8"
              style={{
                background:
                  "linear-gradient(180deg, color-mix(in oklab, var(--ink-2) 80%, transparent), color-mix(in oklab, var(--ink-1) 60%, transparent))",
                border: "1px solid var(--hair-2)",
                boxShadow: "0 30px 60px -30px rgba(0, 0, 0, 0.5)",
              }}
            >
              {/* Name row */}
              <div className="grid grid-cols-1 md:grid-cols-2 gap-4">
                <input
                  type="text"
                  required
                  value={firstName}
                  onChange={(e) => setFirstName(e.target.value)}
                  placeholder="First name"
                  aria-label="First name"
                  className="w-full px-4 py-3.5 rounded-md text-[15px] outline-none focus:border-[color:var(--a1)] transition-colors"
                  style={inputStyle}
                />
                <input
                  type="text"
                  required
                  value={lastName}
                  onChange={(e) => setLastName(e.target.value)}
                  placeholder="Last name"
                  aria-label="Last name"
                  className="w-full px-4 py-3.5 rounded-md text-[15px] outline-none focus:border-[color:var(--a1)] transition-colors"
                  style={inputStyle}
                />
              </div>

              {/* Email */}
              <input
                type="email"
                required
                value={email}
                onChange={(e) => setEmail(e.target.value)}
                placeholder="Email*"
                aria-label="Email address"
                className="mt-4 w-full px-4 py-3.5 rounded-md text-[15px] outline-none focus:border-[color:var(--a1)] transition-colors"
                style={inputStyle}
              />

              {/* Company size */}
              <div className="mt-8">
                <label
                  htmlFor="company-size"
                  className="block text-[15px] font-medium"
                  style={labelStyle}
                >
                  How many employees work at your company?{" "}
                  <span style={{ color: "var(--crit)" }}>*</span>
                </label>
                <p className="mt-1 text-[13px]" style={helperStyle}>
                  This info will help us connect you to the right person.
                </p>
                <div className="mt-3 relative">
                  <select
                    id="company-size"
                    required
                    value={companySize}
                    onChange={(e) => setCompanySize(e.target.value)}
                    className="w-full appearance-none px-4 py-3.5 pr-10 rounded-md text-[15px] outline-none focus:border-[color:var(--a1)] transition-colors"
                    style={inputStyle}
                  >
                    <option value="" disabled>
                      Select an option
                    </option>
                    {COMPANY_SIZES.map((c) => (
                      <option key={c} value={c}>
                        {c}
                      </option>
                    ))}
                  </select>
                  <ChevronDown
                    className="absolute right-3 top-1/2 -translate-y-1/2 pointer-events-none"
                    size={18}
                    style={{ color: "var(--fg-3)" }}
                  />
                </div>
              </div>

              <div className="mt-8 flex justify-center">
                <button
                  type="submit"
                  disabled={submitting}
                  className="btn btn-accent px-10 py-3 min-w-[200px] justify-center disabled:opacity-60 disabled:cursor-not-allowed"
                >
                  {submitting ? "Redirecting…" : "Submit"}
                </button>
              </div>

              <p
                className="mt-5 text-center text-[12px]"
                style={{
                  color: "var(--fg-3)",
                  fontFamily: "var(--font-mono)",
                }}
              >
                {hasCalendly
                  ? "We'll take you to our calendar with your name and email filled in. "
                  : "We'll take you to sign-up with your email pre-filled. "}
                We use what you enter here only to reply to you, as described in
                our{" "}
                <Link
                  href="/privacy-policy"
                  className="underline underline-offset-4"
                >
                  Privacy Policy
                </Link>
                .
              </p>
            </form>
          </div>
        </div>
      </section>
    </main>
  );
}
