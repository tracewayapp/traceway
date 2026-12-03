"use client";

import { useEffect, useState } from "react";
import Link from "next/link";
import { postGiving } from "@/lib/giving";

type Verified = {
  ok: boolean;
};

type State =
  | { phase: "loading" }
  | { phase: "done"; result: Verified }
  | { phase: "failed"; status: number; error: string };

function readToken(): string {
  const params = new URLSearchParams(window.location.hash.slice(1));
  return params.get("token") ?? "";
}

export function GivingVerify() {
  const [state, setState] = useState<State>({ phase: "loading" });

  useEffect(() => {
    let attempt = 0;

    async function confirm() {
      const current = ++attempt;
      const token = readToken();
      // The token is a one-time secret: keep it out of the history and out of
      // any link copied from the address bar.
      window.history.replaceState(
        null,
        "",
        window.location.pathname + window.location.search,
      );
      const result = token
        ? await postGiving<Verified>("verify", { token })
        : ({ ok: false, status: 404, error: "" } as const);
      if (current !== attempt) return;
      if (result.ok) setState({ phase: "done", result: result.data });
      else
        setState({
          phase: "failed",
          status: result.status,
          error: result.error,
        });
    }

    // A second link opened in the same tab changes only the fragment, which
    // reloads nothing.
    function onHashChange() {
      if (!readToken()) return;
      setState({ phase: "loading" });
      void confirm();
    }

    void confirm();
    window.addEventListener("hashchange", onHashChange);
    return () => {
      attempt++;
      window.removeEventListener("hashchange", onHashChange);
    };
  }, []);

  if (state.phase === "loading") {
    return (
      <p className="text-center text-[15px]" style={{ color: "var(--fg-2)" }}>
        Confirming your email…
      </p>
    );
  }

  if (state.phase === "failed") {
    const message =
      state.status === 404
        ? "This link is not valid."
        : state.status === 410
          ? "This link has expired. Send your note again and we'll email you a new one."
          : state.error;
    return (
      <div className="text-center">
        <h1 className="text-3xl md:text-4xl">We couldn&apos;t confirm it.</h1>
        <p className="mt-5 text-[16px]" style={{ color: "var(--fg-2)" }}>
          {message}
        </p>
        <Link href="/giving" className="btn btn-accent mt-8 inline-flex">
          Back to the form
        </Link>
      </div>
    );
  }

  return (
    <div className="text-center">
      <h1 className="text-3xl md:text-4xl">Thank you.</h1>
      <p
        className="mt-5 text-[16px] leading-relaxed max-w-[520px] mx-auto"
        style={{ color: "var(--fg-1)" }}
      >
        Your email is confirmed. We&apos;ll read your note soon, and your coffee
        arrives in your inbox after that.
      </p>
    </div>
  );
}
