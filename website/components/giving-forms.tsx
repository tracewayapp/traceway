"use client";

import { useState, useEffect, type FormEvent, type ReactNode } from "react";
import Link from "next/link";
import { Mail, MailCheck } from "lucide-react";
import {
  GIVING_ENDS,
  NAME_MAX,
  ROLE_MAX,
  TESTIMONIAL_MAX,
  TESTIMONIAL_MIN,
  TESTIMONIAL_MIN_SENTENCES,
  postGiving,
  sentenceCount,
} from "@/lib/giving";

const inputClass =
  "mt-2 w-full px-4 py-3 rounded-md text-[15px] outline-none focus:border-[color:var(--a1)] transition-colors";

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

const formStyle: React.CSSProperties = {
  background:
    "linear-gradient(180deg, color-mix(in oklab, var(--ink-2) 80%, transparent), color-mix(in oklab, var(--ink-1) 60%, transparent))",
  border: "1px solid var(--hair-2)",
  boxShadow: "0 30px 60px -30px rgba(0, 0, 0, 0.5)",
};

function Field({
  id,
  label,
  optional,
  children,
}: {
  id: string;
  label: string;
  optional?: boolean;
  children: ReactNode;
}) {
  return (
    <div className="mt-5 first:mt-0">
      <label
        htmlFor={id}
        className="block text-[14px] font-medium"
        style={labelStyle}
      >
        {label}
        {optional ? (
          <span className="ml-2 text-[12px]" style={{ color: "var(--fg-3)" }}>
            optional
          </span>
        ) : null}
      </label>
      {children}
    </div>
  );
}

function FormError({ message }: { message: string }) {
  if (!message) return null;
  return (
    <p
      role="alert"
      className="mt-4 text-[14px]"
      style={{ color: "var(--crit)", fontFamily: "var(--font-mono)" }}
    >
      {message}
    </p>
  );
}

// The coffee depends on the person opening the confirmation link, so the
// thank-you says so plainly and names the address the link went to.
function Sent({ email }: { email: string }) {
  return (
    <div role="status" className="rounded-[14px] p-6 md:p-8" style={formStyle}>
      <div className="flex gap-3 items-center">
        <MailCheck
          className="size-6 shrink-0"
          style={{ color: "var(--ok)" }}
          aria-hidden
        />
        <h2 className="text-[22px] font-semibold" style={labelStyle}>
          Check your inbox
        </h2>
      </div>
      <p
        className="mt-4 text-[15px] leading-relaxed"
        style={{ color: "var(--fg-1)" }}
      >
        Thank you for writing! We just emailed a link to{" "}
        <strong
          style={{
            color: "var(--fg-0)",
            fontFamily: "var(--font-mono)",
            overflowWrap: "anywhere",
          }}
        >
          {email}
        </strong>
        . Confirm your address so we can review your note.
      </p>
      <ol
        className="mt-4 space-y-2 text-[14px] leading-relaxed"
        style={{ color: "var(--fg-2)" }}
      >
        <li>
          1. Open the email from Traceway and press Confirm Email. The link
          works for 48 hours.
        </li>
        <li>2. We read your note.</li>
        <li>3. Your $5 gift card arrives at the same address.</li>
      </ol>
      <p className="mt-4 text-[13px]" style={{ color: "var(--fg-3)" }}>
        Nothing there? Look in spam or promotions. We can only send the coffee
        once the address is confirmed.
      </p>
    </div>
  );
}

function NameAndEmail({
  prefix,
  name,
  email,
  setName,
}: {
  prefix: string;
  name: string;
  email: string;
  setName: (value: string) => void;
}) {
  return (
    <>
      <Field id={`${prefix}-name`} label="Name">
        <input
          id={`${prefix}-name`}
          type="text"
          required
          maxLength={NAME_MAX}
          autoComplete="name"
          value={name}
          onChange={(e) => setName(e.target.value)}
          className={inputClass}
          style={inputStyle}
        />
      </Field>
      <Field id={`${prefix}-email`} label="Invited email">
        <input
          id={`${prefix}-email`}
          type="email"
          required
          autoComplete="email"
          value={email}
          readOnly
          className={inputClass}
          style={inputStyle}
        />
      </Field>
    </>
  );
}

function SubmitButton({
  sending,
  children,
}: {
  sending: boolean;
  children: ReactNode;
}) {
  return (
    <button
      type="submit"
      disabled={sending}
      className="btn btn-accent mt-6 w-full justify-center py-3 disabled:opacity-60 disabled:cursor-not-allowed"
    >
      {sending ? "Sending…" : children}
    </button>
  );
}

type Invite = { name: string; email: string };
type Access =
  | { phase: "public"; error?: string }
  | { phase: "checking" }
  | { phase: "invited"; invite: string; recipient: Invite };

export function GivingReviews() {
  const [access, setAccess] = useState<Access>({ phase: "public" });

  useEffect(() => {
    let generation = 0;
    async function checkInvite() {
      const current = ++generation;
      const params = new URLSearchParams(location.hash.slice(1));
      const invite = params.get("invite");
      if (params.has("invite") || params.has("email") || params.has("name")) {
        history.replaceState(
          history.state,
          "",
          location.pathname + location.search,
        );
      }
      if (!invite) {
        setAccess({ phase: "public" });
        return;
      }

      setAccess({ phase: "checking" });
      const result = await postGiving<Invite>("invite", { invite });
      if (current !== generation) return;
      if (result.ok && result.data?.email) {
        setAccess({ phase: "invited", invite, recipient: result.data });
      } else {
        setAccess({
          phase: "public",
          error:
            result.ok || result.status === 404
              ? "This invitation is invalid or has already been used."
              : result.error,
        });
      }
    }

    // Only the active effect should take the fragment on initial mount.
    queueMicrotask(() => {
      if (generation === 0 && location.hash) void checkInvite();
    });
    window.addEventListener("hashchange", checkInvite);
    return () => {
      generation++;
      window.removeEventListener("hashchange", checkInvite);
    };
  }, []);

  if (access.phase === "checking") {
    return (
      <p role="status" className="text-center">
        Checking your invitation…
      </p>
    );
  }

  return (
    <>
      {access.phase === "invited" ? (
        <TestimonialForm
          key={access.invite}
          invite={access.invite}
          recipient={access.recipient}
        />
      ) : (
        <div className="rounded-[14px] p-6 md:p-8" style={formStyle}>
          <h2 className="text-[24px] font-semibold" style={labelStyle}>
            Reviews are now invite-only
          </h2>
          <div
            className="mt-4 space-y-4 text-[16px] leading-relaxed"
            style={{ color: "var(--fg-1)" }}
          >
            <p>
              We offer one gift card per person. Bots broke that rule by
              submitting fake reviews in bulk, so we’re sending personal
              invitations to people who use Traceway.
            </p>
            <p>
              We’ll send you a <strong>$5 gift card</strong> for an honest
              review. We welcome criticism as much as praise.
            </p>
            <p>Want an invite? Just email Dusan and he’ll send you a link.</p>
          </div>
          <a
            className="btn btn-accent mt-5 w-full justify-center"
            href="mailto:dusan@tracewayapp.com?subject=Traceway%20review%20invitation"
          >
            <Mail className="size-4 shrink-0" aria-hidden />
            dusan@tracewayapp.com
          </a>
          <FormError message={access.error ?? ""} />
        </div>
      )}
      <p
        className="mt-6 text-[13px] leading-relaxed"
        style={{ color: "var(--fg-2)" }}
      >
        One $5 gift card per person, delivered by email through Tremendous. The
        offer runs through {GIVING_ENDS}. We’ll only publish your review with
        your permission and will disclose that you received a gift card.{" "}
        <Link
          href="/privacy-policy#reviews"
          className="underline underline-offset-4"
        >
          Privacy Policy
        </Link>
      </p>
    </>
  );
}

function TestimonialForm({
  invite,
  recipient,
}: {
  invite: string;
  recipient: Invite;
}) {
  const [name, setName] = useState(recipient.name);
  const email = recipient.email;
  const [role, setRole] = useState("");
  const [body, setBody] = useState("");
  const [publishConsent, setPublishConsent] = useState(false);
  const [sending, setSending] = useState(false);
  const [sent, setSent] = useState(false);
  const [error, setError] = useState("");

  const length = Array.from(body.trim()).length;
  const sentences = sentenceCount(body);

  async function handleSubmit(e: FormEvent) {
    e.preventDefault();
    if (length < TESTIMONIAL_MIN || sentences < TESTIMONIAL_MIN_SENTENCES) {
      setError(
        `Please write at least ${TESTIMONIAL_MIN_SENTENCES} complete sentences and ${TESTIMONIAL_MIN} characters.`,
      );
      return;
    }
    setSending(true);
    setError("");
    const result = await postGiving("testimonials", {
      invite,
      name: name.trim(),
      email: email.trim(),
      role: role.trim(),
      body: body.trim(),
      publishConsent,
    });
    setSending(false);
    if (result.ok) setSent(true);
    else setError(result.error);
  }

  if (sent) return <Sent email={email.trim()} />;

  return (
    <form
      onSubmit={handleSubmit}
      className="rounded-[14px] p-6 md:p-8"
      style={formStyle}
    >
      <NameAndEmail
        prefix="testimonial"
        name={name}
        email={email}
        setName={setName}
      />
      <Field id="testimonial-role" label="Role and company" optional>
        <input
          id="testimonial-role"
          type="text"
          maxLength={ROLE_MAX}
          autoComplete="organization-title"
          placeholder="Backend lead, Acme"
          value={role}
          onChange={(e) => setRole(e.target.value)}
          className={inputClass}
          style={inputStyle}
        />
      </Field>
      <Field id="testimonial-body" label="How is Traceway working for you?">
        <p
          id="testimonial-hint"
          className="mt-1 text-[13px] leading-relaxed"
          style={{ color: "var(--fg-2)" }}
        >
          Write at least {TESTIMONIAL_MIN_SENTENCES} complete sentences (
          {TESTIMONIAL_MIN} characters minimum). What did you use before? What
          did Traceway help you fix? What could we improve?
        </p>
        <textarea
          id="testimonial-body"
          required
          minLength={TESTIMONIAL_MIN}
          maxLength={TESTIMONIAL_MAX}
          rows={7}
          value={body}
          onChange={(e) => {
            setBody(e.target.value);
            setError("");
          }}
          aria-describedby="testimonial-hint testimonial-count"
          placeholder="We started using Traceway when…"
          className={`${inputClass} resize-y leading-relaxed`}
          style={inputStyle}
        />
        <p
          id="testimonial-count"
          className="mt-1.5 text-right text-[12px] tabular-nums"
          style={{
            color:
              length > 0 &&
              (length < TESTIMONIAL_MIN ||
                sentences < TESTIMONIAL_MIN_SENTENCES)
                ? "var(--fg-1)"
                : "var(--fg-2)",
            fontFamily: "var(--font-mono)",
          }}
        >
          {Math.min(sentences, TESTIMONIAL_MIN_SENTENCES)} /{" "}
          {TESTIMONIAL_MIN_SENTENCES} sentences ·{" "}
          {length < TESTIMONIAL_MIN
            ? `${length} / ${TESTIMONIAL_MIN} characters`
            : `${length} / ${TESTIMONIAL_MAX}`}
        </p>
      </Field>
      <label
        className="mt-4 flex items-start gap-3 text-[14px] leading-snug cursor-pointer"
        style={{ color: "var(--fg-1)" }}
      >
        <input
          type="checkbox"
          checked={publishConsent}
          onChange={(e) => setPublishConsent(e.target.checked)}
          className="mt-0.5 size-4 shrink-0 accent-[color:var(--a1)]"
        />
        <span>
          You may publish this on tracewayapp.com with my name and role.
        </span>
      </label>
      <SubmitButton sending={sending}>Send it</SubmitButton>
      <FormError message={error} />
    </form>
  );
}
