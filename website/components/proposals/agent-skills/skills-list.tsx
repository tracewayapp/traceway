import Link from "next/link";
import { ArrowRight } from "lucide-react";

import { SKILLS_GITHUB_URL } from "@/lib/links";

type TreeLine = { text: string; kind: "dir" | "skill" | "ref" | "more" };

// The real layout of tracewayapp/skills: skills/ and plugins/tw-write/ (see .github/skills-mirror/README.md).
// Reference counts are the .md files beside each SKILL.md in skills/ and plugins/tw-write/skills/.
const TREE: TreeLine[] = [
  { text: "skills/", kind: "dir" },
  { text: "├── traceway-setup/", kind: "dir" },
  { text: "│   ├── SKILL.md", kind: "skill" },
  { text: "│   ├── ai-usage.md", kind: "ref" },
  { text: "│   ├── frontend-js.md", kind: "ref" },
  { text: "│   ├── kubernetes.md", kind: "ref" },
  { text: "│   └── … 11 more references", kind: "more" },
  { text: "├── traceway/", kind: "dir" },
  { text: "│   ├── SKILL.md", kind: "skill" },
  { text: "│   ├── performance.md", kind: "ref" },
  { text: "│   └── rum.md", kind: "ref" },
  { text: "└── traceway-learn/", kind: "dir" },
  { text: "    ├── SKILL.md", kind: "skill" },
  { text: "    ├── on-call.md", kind: "ref" },
  { text: "    └── … 9 more references", kind: "more" },
  { text: "plugins/tw-write/skills/", kind: "dir" },
  { text: "└── traceway-write/", kind: "dir" },
  { text: "    ├── SKILL.md", kind: "skill" },
  { text: "    ├── incident-actions.md", kind: "ref" },
  { text: "    └── … 10 more references", kind: "more" },
];

const COLOR: Record<TreeLine["kind"], string> = {
  dir: "var(--fg-0)",
  skill: "var(--a2)",
  ref: "var(--fg-2)",
  more: "var(--fg-3)",
};

const SKILLS = [
  {
    name: "/traceway-setup",
    line: "Reads your repo, proposes the projects, instruments them and checks the data arrives.",
  },
  {
    name: "/traceway",
    line: "Installs the CLI, then follows exceptions, logs and traces to the root cause.",
  },
  {
    name: "/traceway-learn",
    line: "Explains every part of Traceway, from the impact score to escalation policies.",
  },
  {
    name: "/traceway-write",
    line: "Acknowledges pages, archives issues and edits alert rules once an admin allows it.",
  },
];

// P10 (V22 rhythm): the skill files on the left, what each skill does on the right.
export function SkillsList() {
  return (
    <section
      data-proposal="agent-skills-skills"
      data-code="P10"
      data-title="The four skills"
      className="py-20 md:py-24"
    >
      <div className="wrap">
        <h2
          className="max-w-[24ch]"
          style={{ fontSize: "clamp(26px, 2.6vw, 38px)" }}
        >
          Your agent loads the skill the task needs,{" "}
          <em>from instrumenting the repo to acknowledging the page.</em>
        </h2>
        <p className="muted mt-4 max-w-[560px] text-pretty">
          Each skill is a SKILL.md with reference files the agent opens only
          when the task calls for them.
        </p>
        <div className="mt-10 grid gap-10 md:grid-cols-[7fr_4fr] md:gap-12">
          <div className="term min-w-0">
            <div className="term-head">
              <span className="tdot" style={{ background: "#ff5a5f" }} />
              <span className="tdot" style={{ background: "#ffd166" }} />
              <span className="tdot" style={{ background: "#22e0a8" }} />
              <span className="ttl">tracewayapp/skills</span>
            </div>
            <div className="term-body overflow-x-auto">
              {TREE.map((l, i) => (
                <div
                  key={i}
                  className="whitespace-pre text-[12px] sm:text-[13px]"
                  style={{ color: COLOR[l.kind] }}
                >
                  {l.text}
                </div>
              ))}
            </div>
          </div>
          <div className="flex flex-col">
            <ul className="space-y-6">
              {SKILLS.map((s) => (
                <li key={s.name}>
                  <h3 className="font-mono text-[15px] font-semibold leading-snug tracking-normal text-fg-0">
                    {s.name}
                  </h3>
                  <p className="mt-1 text-[14px] leading-normal text-fg-2">
                    {s.line}
                  </p>
                </li>
              ))}
            </ul>
            <div className="mt-8">
              <Link
                href={SKILLS_GITHUB_URL}
                target="_blank"
                rel="noopener noreferrer"
                className="btn btn-ghost btn-sm"
              >
                Read the skills on GitHub
                <ArrowRight className="h-3.5 w-3.5" />
              </Link>
            </div>
          </div>
        </div>
      </div>
    </section>
  );
}
