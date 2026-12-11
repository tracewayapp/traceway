import type { FaqEntry } from "@/components/faq-structured-data";

// The owner's own words for why a coding agent needs Traceway. The page at
// /cant-my-ai-just-do-this shows them as written; the home page asks the same
// things as questions. Plain strings, because they also feed structured data.

export const AI_CAN_SEE_PATH = "/cant-my-ai-just-do-this";
export const AI_CAN_SEE_TITLE = "Can't my AI just do this?";
export const AI_CAN_SEE_ONE_LINER = "AI can fix it. It just can't see it. Traceway turns the lights on.";
export const AI_CAN_SEE_VIDEO = { src: "/videos/ai-can-see.mp4", poster: "/videos/ai-can-see.jpg", seconds: 47 };

export const AI_CAN_SEE_POINTS: { title: string; body: string }[] = [
  {
    title: "AI only sees the recipe. It never sees what happened in the kitchen.",
    body: "When you ask Claude or ChatGPT to fix your app, it reads your code. Code is like a recipe: it says what should happen. But bugs happen in the real world. A database was slow, a customer clicked something strange, a server timed out at 3am. None of that is in the recipe. The AI wasn't there.",
  },
  {
    title: "AI isn't watching. It only wakes up when you talk to it.",
    body: "People picture AI as something running in the background, keeping an eye on things. It isn't. It's more like a very smart consultant you call: it knows nothing until you call, and it forgets when you hang up. Something has to sit inside your app 24/7, writing down everything that happens. That's Traceway.",
  },
  {
    title: "“How does it even know it's broken?” It doesn't, unless something tells it.",
    body: "That's the key point. Open any trace in Traceway: one customer request took almost 2 seconds, and you can see every step. This database lookup took this long, these reviews loaded one at a time instead of all together, and here, in red, is the step that failed. No AI can invent that information. It has to be recorded as it happens.",
  },
  {
    title: "So the way AI fixes things is by having Traceway.",
    body: "Think of a doctor and an X-ray. The doctor is the expert, but without the X-ray they're guessing from the outside. Traceway is the X-ray. Claude Code, Cursor and Codex can plug into it with a single install command and dig into live production data. The AI does the thinking. Traceway gives it something real to think about.",
  },
];

// The same four points, asked the way people type them into a search box or a chat.
export const AI_CAN_SEE_FAQ: FaqEntry[] = [
  {
    q: "Can't my AI just fix production bugs on its own?",
    a: `${AI_CAN_SEE_ONE_LINER} ${AI_CAN_SEE_POINTS[0].body}`,
  },
  {
    q: "Isn't AI already watching my app in the background?",
    a: AI_CAN_SEE_POINTS[1].body,
  },
  {
    q: "How does AI know something is broken in production?",
    a: `It doesn't, unless something tells it. ${AI_CAN_SEE_POINTS[2].body}`,
  },
  {
    q: "How do I let Claude Code, Cursor or Codex see my production data?",
    a: `${AI_CAN_SEE_POINTS[3].body} The command is npx skills add tracewayapp/skills --all.`,
  },
];
