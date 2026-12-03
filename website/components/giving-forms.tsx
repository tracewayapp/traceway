"use client";

import {
  useState,
  useSyncExternalStore,
  type FormEvent,
  type ReactNode,
} from "react";
import { MailCheck } from "lucide-react";
import {
  NAME_MAX,
  ROLE_MAX,
  TESTIMONIAL_MAX,
  TESTIMONIAL_MIN,
  postGiving,
  prefillSnapshot,
  serverPrefill,
  subscribePrefill,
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
        . Open it to confirm the address is yours: that&apos;s what gets you
        the coffee.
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
        <li>3. Your coffee gift card arrives at the same address.</li>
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
  setEmail,
}: {
  prefix: string;
  name: string;
  email: string;
  setName: (value: string) => void;
  setEmail: (value: string) => void;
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
      <Field id={`${prefix}-email`} label="Email">
        <input
          id={`${prefix}-email`}
          type="email"
          required
          autoComplete="email"
          value={email}
          onChange={(e) => setEmail(e.target.value)}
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

export function TestimonialForm() {
  // Name and email start from the link that brought the person here, until
  // they type their own.
  const prefill = useSyncExternalStore(
    subscribePrefill,
    prefillSnapshot,
    serverPrefill,
  );
  const [typedName, setName] = useState<string | null>(null);
  const [typedEmail, setEmail] = useState<string | null>(null);
  const name = typedName ?? prefill.name;
  const email = typedEmail ?? prefill.email;
  const [role, setRole] = useState("");
  const [body, setBody] = useState("");
  const [publishConsent, setPublishConsent] = useState(false);
  const [sending, setSending] = useState(false);
  const [sent, setSent] = useState(false);
  const [error, setError] = useState("");

  async function handleSubmit(e: FormEvent) {
    e.preventDefault();
    setSending(true);
    setError("");
    const result = await postGiving("testimonials", {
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

  const length = body.trim().length;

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
        setEmail={setEmail}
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
          You could tell us what it helped you find or fix, what is missing or
          gets in your way, and what you used before.
        </p>
        <textarea
          id="testimonial-body"
          required
          minLength={TESTIMONIAL_MIN}
          maxLength={TESTIMONIAL_MAX}
          rows={7}
          value={body}
          onChange={(e) => setBody(e.target.value)}
          aria-describedby="testimonial-hint testimonial-count"
          placeholder="A few lines is plenty."
          className={`${inputClass} resize-y leading-relaxed`}
          style={inputStyle}
        />
        <p
          id="testimonial-count"
          className="mt-1.5 text-right text-[12px] tabular-nums"
          style={{
            color:
              length > 0 && length < TESTIMONIAL_MIN
                ? "var(--fg-1)"
                : "var(--fg-3)",
            fontFamily: "var(--font-mono)",
          }}
        >
          {length < TESTIMONIAL_MIN
            ? `${length} / at least ${TESTIMONIAL_MIN} characters`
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
