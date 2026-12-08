# AI SRE (Traceway Cloud)

AI SRE is Traceway Cloud's agent for production errors. When a project gets a new issue, it reads the stack trace and the project's GitHub repository, finds the cause, and opens a draft pull request whose fix passed the repository's tests in a clean sandbox. When the fix is not proven, or pull requests are off for the project, it opens a GitHub issue with the cause and the suggested change instead. It never merges. Its Slack bot answers questions about the organization's issues.

It exists only on Traceway Cloud (`cloud.tracewayapp.com`): the `sre` commands and the AI SRE tools are there only when the CLI or MCP server is connected to Cloud. It is set up per organization, by an organization admin, and every command acts on the organization of the current project.

Setup stays in the dashboard's AI SRE page (`/ai-sre`): connecting GitHub and Slack, picking the repository of each project, and adding a card. The write commands start investigations, turn AI SRE on or off and set the monthly maximum. Writes need a write credential and the organization's Agent Access, like every other write.

#### Is it on, and what has it cost?

1. `sre status` (MCP `get_ai_sre`): on, off (paused by an admin) or not enabled; what it is working on now, with the step each investigation is on (waiting to start, finding the cause, testing the fix, opening the fix on GitHub); this month's spend against the monthly maximum; free bug fixes left; the price of a bug fix and of a Slack answer; the repository of each project. A project without a repository is not watched.
2. `sre reports` (MCP `list_ai_sre_reports`): the investigations, newest first, with the issue hash, the result (pull request, GitHub issue, failed, canceled) and the GitHub link.

#### Investigate an issue

Only when the user asks for it: an investigation is billed once the organization's free bug fixes are used.

1. Find the hash with `exceptions list`, or take it from the issue URL (`/issues/<hash>`).
2. `sre investigate <hash>` (MCP `investigate_issue`). The project must be connected to a repository on the AI SRE page; `sre status` shows which are.
3. It takes a few minutes. Follow it with `sre reports`: the result links the pull request or the GitHub issue. A failed or canceled investigation is not charged.

New issues are investigated on their own once AI SRE is on, so this is for older issues and for trying again.

#### Turn it on or off

- `sre enable` (MCP `set_ai_sre_enabled` with `enabled: true`) resumes AI SRE, or subscribes the add-on with the card the organization already has with Stripe. If it has none, nothing is charged and the result gives the AI SRE page's link, where a person adds a card. Pass that link on; never ask for card details.
- `sre disable` pauses it: no investigations and no Slack answers until it is turned back on. Billing stays set up.

#### Cap the bill

`sre limit <dollars>` (MCP `set_ai_sre_monthly_limit`) sets the most AI SRE may bill in a month. When it is reached, AI SRE stops until the next billing month. Use the amount the user gave; do not suggest one.

## Command mapping

| CLI (`traceway-write`) | MCP tool | Changes |
|---|---|---|
| `sre status` | `get_ai_sre` | Nothing |
| `sre reports [--page N --page-size N]` | `list_ai_sre_reports` | Nothing |
| `sre investigate <hash>` | `investigate_issue` | Starts a billed investigation |
| `sre enable` / `sre disable` | `set_ai_sre_enabled` | Turns AI SRE on (may start the add-on's subscription) or off |
| `sre limit <dollars>` | `set_ai_sre_monthly_limit` | The monthly maximum |
