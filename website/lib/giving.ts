import { CLOUD_ORIGIN } from "@/lib/referral";

// Traceway Cloud runs the program: it stores the notes people send,
// emails the confirmation links and sends the gift cards.
const GIVING_API = (
  process.env.NEXT_PUBLIC_CLOUD_API_URL ?? CLOUD_ORIGIN
).replace(/\/+$/, "");

export const GIVING_ENDS = "January 7, 2027";

export const TESTIMONIAL_MIN = 80;
export const TESTIMONIAL_MIN_SENTENCES = 3;
export const TESTIMONIAL_MAX = 2000;
export const NAME_MAX = 100;
export const ROLE_MAX = 120;

const GENERIC_ERROR =
  "Something went wrong on our side. Try again in a minute.";

export type GivingResponse<T> =
  | { ok: true; data: T }
  | { ok: false; status: number; error: string };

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

// Match the Cloud validator. A period inside a URL or a number is not a
// boundary, and a run of punctuation only ends one sentence.
export function sentenceCount(text: string): number {
  let count = 0;
  let hasWords = false;
  for (const match of text.matchAll(
    /[\p{L}\p{N}]|[。！？]|[.!?](?=["'”’)}\]]*(?:\s|$))/gu,
  )) {
    if (/[\p{L}\p{N}]/u.test(match[0])) {
      hasWords = true;
    } else if (hasWords) {
      count++;
      hasWords = false;
    }
  }
  return count;
}
