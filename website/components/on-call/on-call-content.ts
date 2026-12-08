// The words of /product/on-call. Every section component renders its copy from this file.

export type Split = { grey: string; ink: string; after?: string };
export type Shot = { src: string; alt: string; width: number; height: number };
export type Seg = string | { code: string };
export type Answer = string | Seg[];

export type SectionId =
  | "pages"
  | "rotations"
  | "escalation"
  | "nudge"
  | "acknowledge"
  | "rules"
  | "who"
  | "record";

export type OnCallSection = {
  id: SectionId;
  title: Split;
  description: string;
  bullets: string[];
  // Set where the section shows a whole capture; cropped captures live in on-call-parts.tsx.
  image?: Shot;
};

export const ON_CALL_HERO = {
  title: { grey: "Page the person on call", ink: "from the same tool that caught the error." } as Split,
  sub: "Traceway already knows your error rate spiked, so On-Call takes that alert to whoever is on call and keeps escalating until a person acknowledges it. Rotating schedules, escalation policies and each responder's own notification rules sit next to the stack trace, so the person you wake up starts on the evidence.",
  primary: { label: "Read the Docs", href: "https://docs.tracewayapp.com/learn/on-call" },
  secondary: { label: "Try Traceway Cloud", href: "https://cloud.tracewayapp.com/register" },
  replaces: "Replaces PagerDuty",
};

export const ON_CALL_SECTIONS: OnCallSection[] = [
  {
    id: "pages",
    title: { grey: "A rule that fires sixty times", ink: "still opens one page." },
    description:
      "A page is the incident your team works on, and messages are only how it reaches people. While it is unresolved, the same condition raises its event count instead of opening a new incident, and it never restarts the escalation clock. A flapping error costs your team one page and exactly the notifications its policy calls for.",
    bullets: [
      "Re-fires raise the count and notify nobody",
      "Duplicates never reset the escalation clock",
      "Every page shows its status and level",
      "Resolving lets the next occurrence page fresh",
    ],
    image: {
      src: "/images/oncall-pages.png",
      alt: "The on-call queue: a latency page still open, a monitor page acknowledged, and an error-rate page that has fired nine times and is still one page",
      width: 2128,
      height: 1022,
    },
  },
  {
    id: "rotations",
    title: { grey: "Stack the day and night rotations", ink: "and the bottom row shows who gets paged." },
    description:
      "Layers describe how your team really works. A daytime layer rotates over the whole team, an overnight layer rotates over the smaller group who signed up for nights, and each one is restricted to its own window. Later layers take precedence, so the Schedule row at the bottom shows the one person who gets paged at any moment, and a gap in it means nobody is on call.",
    bullets: [
      "Rotate daily, weekly or every N days",
      "Choose the handoff time and day",
      "Restrict each layer by hour or weekday",
      "Handoffs keep local time through daylight saving",
      "Preview the timeline before anyone gets paged",
    ],
  },
  {
    id: "escalation",
    title: { grey: "Escalation keeps climbing", ink: "until somebody acknowledges the page." },
    description:
      "A delivered message stops nothing, so a policy climbs level by level until someone takes the incident: the primary schedule first, the secondary five minutes later, and a named engineer ten minutes after that. Targets resolve to people when the step runs, so a schedule step reaches whoever is on call at that moment, including an override that started a minute ago.",
    bullets: [
      "Target schedules, teams, people or channels",
      "Delays per step and up to five repeats",
      "Urgency picks each responder's chain",
      "Policy edits never change open pages",
    ],
  },
  {
    id: "nudge",
    title: { grey: "Each responder's chain starts quiet", ink: "and gets louder until they acknowledge." },
    description:
      "Every responder keeps one chain for high urgency pages and one for low. A typical high urgency chain posts to Slack at once, emails you after two minutes and sends a Pushover push to your phone after five. The whole chain is scheduled the moment the page reaches you, and acknowledging cancels every step that has not fired yet, so if you take the incident in the first thirty seconds your phone stays quiet.",
    bullets: [
      "Email, Slack, Pushover and Telegram",
      "SMS where the server has Twilio",
      "Separate chains for high and low urgency",
      "Acknowledging cancels the rest of your chain",
      "With no methods, your account email is paged",
    ],
  },
  {
    id: "acknowledge",
    title: { grey: "Tap the link in the notification", ink: "to acknowledge without logging in." },
    description:
      "Every delivery to a person carries its own acknowledge link, and one tap on the acknowledge button it opens stops the escalation. You need no session, no password manager and no SSO round trip at 3am. The link can acknowledge that one page and nothing else, and it stops working once the page is resolved.",
    bullets: [
      "One single-purpose token per delivery, stored hashed",
      "Email scanners that open links cannot acknowledge",
      "Credited to the person it was sent to",
      "Acknowledging never needs write access",
    ],
  },
  {
    id: "rules",
    title: { grey: "Any alert rule you already have", ink: "can page a person instead of posting to a channel." },
    description:
      "Paging is a channel type, so you create an escalation channel, point it at a policy and attach any existing alert rule to it. When the rule fires it opens a page where other channels would send a message. The Test button opens a real page and runs the real escalation, which is the only honest way to find out whether your rotation and your phone both work.",
    bullets: [
      "No separate alerting config to sync",
      "Error, latency, metric and no-data rules can page",
      "One policy serves the whole organization",
      "Test the real chain before relying on it",
    ],
  },
  {
    id: "who",
    title: { grey: "Never ask “who is on call?” in Slack again,", ink: "because the issue already names them." },
    description:
      "The Overview tab shows the current responder and the next one up for every team and schedule, with the time each shift ends. The issue page shows the same answer for its project, so while you read a stack trace you already know which team owns it and who to pull in.",
    bullets: [
      "Current and next on-call, per schedule",
      "Shown on the issue page",
      "One owning team per project",
    ],
    image: {
      src: "/images/oncall-overview.png",
      alt: "The Shoply Engineering team: Grace Kim on call for Shoply Primary On-Call with Daniel Okafor next, Maya Torres on Shoply Secondary On-Call with Tomas Alvarez next, and the team's projects Shoply API and Shoply Storefront",
      width: 978,
      height: 780,
    },
  },
  {
    id: "record",
    title: { grey: "When someone says they never got paged,", ink: "the delivery log shows every attempt." },
    description:
      "Each page shows its escalation chain with the current level, and every delivery attempt with its destination and outcome. Nothing is sent from inside the request that triggered it: the level advance and its deliveries commit together to a durable outbox, so a crash mid-incident cannot lose a page. Personal phone numbers and email overrides are masked in the log.",
    bullets: [
      "Level and deliveries commit in one transaction",
      "Retries after 1, 5, 15 and 60 minutes",
      "Acknowledging cancels queued deliveries for good",
      "Queue depth and age on /api/health/deep",
    ],
  },
];

export const ON_CALL_CALL = {
  title: "Move your pager into Traceway this month.",
  description:
    "Bring your current rotation to a 30-minute call and we will set up the schedule and the escalation policy with you.",
  docsHref: "https://docs.tracewayapp.com/learn/on-call",
};

export const ON_CALL_FAQ_TITLE = "Questions about on-call and paging";

export const ON_CALL_FAQ: { q: string; a: Answer }[] = [
  {
    q: "Do I still need PagerDuty?",
    a: "You do not need it for the paging loop itself. Traceway covers rotating schedules with stacked layers and restrictions, overrides, multi-level escalation policies with repeat, per-responder notification rules per urgency, deduplicated incidents, and acknowledge links that work without logging in. The difference is that the alert, the stack trace, the trace and the page live in one place, so the person you woke up lands on the evidence instead of a link to another tool.",
  },
  {
    q: "What stops a noisy alert from paging me sixty times?",
    a: "Deduplication does, because while a page is unresolved the same rule and dedup token raise the event count of the existing page instead of opening a new one. The counter goes up, the escalation clock is untouched, and nobody is notified again. Your escalation policy and your own chain decide how many notifications go out, never the number of times the condition fired.",
  },
  {
    q: "How do I handle a vacation or a swapped shift?",
    a: "Add an override for the dates. It beats every layer for that window, can cover up to 30 days and ends on its own when the dates pass, so there is no rotation to reshuffle and nothing to remember to put back. Any member of the organization can create one, because covering for a teammate should not need an administrator.",
  },
  {
    q: "What happens if nobody acknowledges?",
    a: [
      "The policy keeps climbing: each step waits its configured delay, then notifies the next set of targets. After the last step, ",
      { code: "Repeat" },
      " sends the whole chain around again up to five more times. Once the policy is exhausted the page stays open and visible in the queue, but nothing further is sent.",
    ],
  },
  {
    q: "Does SMS work on a self-hosted instance?",
    a: [
      "It needs Twilio credentials on your server: ",
      { code: "TWILIO_ACCOUNT_SID" },
      ", ",
      { code: "TWILIO_AUTH_TOKEN" },
      " and one sender, either ",
      { code: "TWILIO_FROM_NUMBER" },
      " or ",
      { code: "TWILIO_MESSAGING_SERVICE_SID" },
      ". Without them SMS is not offered at all, so a phone number is never silently accepted and then dropped. Slack, Pushover and Telegram need nothing beyond the webhook or token each responder adds to their own contact method. Email depends on the server, so configure SMTP before you rely on it: with SMTP off, Traceway logs the message instead of sending it.",
    ],
  },
  {
    q: "Can someone with read-only access acknowledge a page?",
    a: "Yes, deliberately: acknowledging and resolving need project read access and nothing more. A responder paged at 3am is never blocked from taking the incident by a permissions check, and the acknowledge link in the notification works without a session at all.",
  },
  {
    q: "How does Traceway reach the person on call?",
    a: "Traceway reaches them through the contact methods each responder adds for themselves: email, Slack, Pushover, Telegram, and SMS when the server has Twilio configured. Each person keeps one chain for high urgency pages and one for low, with a delay per step, and someone with no contact methods is paged on their account email. Traceway does not place voice calls and has no mobile app of its own, so the alert on your phone arrives through Pushover, Telegram or Slack.",
  },
  {
    q: "Who is on call when two layers overlap?",
    a: "A schedule puts exactly one person on call at any moment. Where layers overlap, the layer further down the list wins, an override beats every layer, and the newer of two overlapping overrides wins. If no layer covers a moment nobody is on call, so check the Schedule row for gaps, and put a team or a second schedule in the same escalation step when two people must be woken at once.",
  },
  {
    q: "How do I set up on-call?",
    a: "It takes five steps: an organization owner or admin creates a team, builds its schedule and writes an escalation policy, anyone with write access on the project attaches alert rules to an escalation channel, and every responder adds their own contact methods. Then send a test page through the channel, which opens a real page and runs the real escalation.",
  },
  {
    q: "How much does on-call cost?",
    a: "On-call is part of every Traceway plan, with no add-on and no per-host or per-seat fees. On Cloud you pay for exceptions and ingested data: Starter is free with 10k exceptions and 1 GB a month for up to 3 team members, and Premium is $24.99 a month for 1M exceptions, 150 GB and unlimited team members. Self-hosting is free under the MIT license, with every feature included.",
  },
  {
    q: "Can I see the pages of every project in one place?",
    a: "Yes: in an organization with more than one project, the organization's On-Call page lists the pages of every project with their severity, status and when each was opened, and it refreshes itself every minute. You can filter it by status, search the subject and rule name, and open any page in its own project.",
  },
  {
    q: "Can an AI agent or the CLI configure on-call?",
    a: "Yes: the write CLI traceway-write and the write MCP server can create teams, schedules, overrides, escalation policies and escalation channels, plus your own contact methods and notification chains. Writes need Allow agent writes switched on for the organization and the same roles as the dashboard. Every agent write is recorded in the organization's agent activity log.",
  },
  {
    q: "What are the limits on schedules and escalation policies?",
    a: "A schedule holds up to 20 layers with 50 members and 10 restrictions each, and a custom rotation repeats every 1 to 365 days. An escalation policy has up to 10 steps with 10 targets each, a delay of 1 to 1440 minutes per step and up to 5 repeats. Each responder's notification chain holds up to 10 steps with delays of 0 to 120 minutes, and an override covers at most 30 days.",
  },
];

export function section(id: SectionId): OnCallSection {
  const found = ON_CALL_SECTIONS.find((s) => s.id === id);
  if (!found) throw new Error(`Unknown on-call section ${id}`);
  return found;
}
