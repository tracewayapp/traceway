import { CLOUD_ORIGIN } from "@/lib/referral";

// Traceway Cloud runs the program: it stores the notes people send,
// emails the confirmation links and sends the gift cards.
const GIVING_API = (
  process.env.NEXT_PUBLIC_CLOUD_API_URL ?? CLOUD_ORIGIN
).replace(/\/+$/, "");

export const GIVING_ENDS = "January 7, 2027";

export const TESTIMONIAL_MIN = 40;
export const TESTIMONIAL_MAX = 2000;
export const NAME_MAX = 100;
export const ROLE_MAX = 120;

const GENERIC_ERROR =
  "Something went wrong on our side. Try again in a minute.";

export type GivingResponse<T> =
  { ok: true; data: T } | { ok: false; status: number; error: string };

export async function postGiving<T = unknown>(
  path: string,
  body: unknown,
): Promise<GivingResponse<T>> {
  let response: Response;
  try {
    response = await fetch(`${GIVING_API}/api/giving/${path}`, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(body),
    });
  } catch {
    return {
      ok: false,
      status: 0,
      error: "We couldn't reach Traceway. Check your connection and try again.",
    };
  }

  let payload: unknown = null;
  try {
    payload = await response.json();
  } catch {
    payload = null;
  }

  if (response.ok) return { ok: true, data: payload as T };

  const message =
    payload && typeof payload === "object" && "error" in payload
      ? String((payload as { error: unknown }).error ?? "")
      : "";
  const showsMessage = [409, 410, 422, 429].includes(response.status);
  return {
    ok: false,
    status: response.status,
    error: showsMessage && message ? message : GENERIC_ERROR,
  };
}

// The dashboard card and the review email link here with the person's name and
// email in the fragment (#name=...&email=...), so the form starts filled in.
// The fragment never reaches a server, a log or a Referer header, and it is
// removed from the address as soon as it is read.
type Prefill = { name: string; email: string };

function takePrefill(): Prefill {
  if (typeof window === "undefined" || !window.location.hash) {
    return { name: "", email: "" };
  }
  const params = new URLSearchParams(window.location.hash.slice(1));
  const name = (params.get("name") ?? "").trim().slice(0, NAME_MAX);
  const raw = (params.get("email") ?? "").trim();
  const email =
    raw.length <= 254 && /^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(raw) ? raw : "";
  if (params.has("name") || params.has("email")) {
    window.history.replaceState(
      null,
      "",
      window.location.pathname + window.location.search,
    );
  }
  return { name, email };
}

// Read once, then kept, so React sees the same object on every render. On the
// server (static export) there is nothing to read.
let prefill: Prefill | null = null;
const NO_PREFILL: Prefill = { name: "", email: "" };

export function prefillSnapshot(): Prefill {
  prefill ??= takePrefill();
  return prefill;
}

export function serverPrefill(): Prefill {
  return NO_PREFILL;
}

export function subscribePrefill(): () => void {
  return () => {};
}
