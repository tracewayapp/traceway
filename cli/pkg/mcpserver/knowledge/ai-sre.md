# AI SRE (Traceway Cloud)

AI SRE is Traceway Cloud's agent for production errors. When a project gets a new issue, it reads the stack trace and the project's GitHub repository, finds the cause, and opens a draft pull request whose fix passed the repository's tests in a clean sandbox. When the fix is not proven, or pull requests are off for the project, it opens a GitHub issue with the cause and the suggested change instead. It never merges. Its Slack bot answers questions about the organization's issues.

<!-- cli -->
It exists only on Traceway Cloud (`cloud.tracewayapp.com`): the `sre` commands are there only when the CLI is connected to Cloud. It is set up per organization, by an organization admin, and every command acts on the organization of the current project.
<!-- mcp -->
It exists only on Traceway Cloud (`cloud.tracewayapp.com`): the AI SRE tools are there only when the MCP server is Cloud's. It is set up per organization, by an organization admin, and every tool acts on the organization of the current project.
<!-- end -->

Setup stays in the dashboard's AI SRE page (`/ai-sre`): connecting GitHub and Slack, picking the repository of each project, and adding a card. The writes start investigations, turn AI SRE on or off and set the monthly maximum. They need a write credential and the organization's Agent Access, like every other write.

#### Is it on, and what has it cost?

<!-- cli -->
1. `sre status`: on (or on only for its free bug fixes), off (paused by an admin) or not enabled; what it is working on now, with the step each investigation is on (waiting to start, finding the cause, testing the fix, opening the fix on GitHub); this month's spend against the monthly maximum; free bug fixes left; the price of a bug fix and of a Slack answer; the repository of each project. A project without a repository is not watched.
2. `sre reports`: the investigations, newest first, with the issue hash, the result (pull request, GitHub issue, failed, canceled) and the GitHub link.
<!-- mcp -->
1. `get_ai_sre`: on (or on only for its free bug fixes), off (paused by an admin) or not enabled; what it is working on now, with the step each investigation is on (waiting to start, finding the cause, testing the fix, opening the fix on GitHub); this month's spend against the monthly maximum; free bug fixes left; the price of a bug fix and of a Slack answer; the repository of each project. A project without a repository is not watched.
2. `list_ai_sre_reports`: the investigations, newest first, with the issue hash, the result (pull request, GitHub issue, failed, canceled) and the GitHub link.
<!-- end -->

#### Investigate an issue

Only when the user asks for it: an investigation is billed once the organization's free bug fixes are used. Asking again while the issue is being investigated joins that investigation instead of starting a second one.

<!-- cli -->
1. Find the hash with `exceptions list`, or take it from the issue URL (`/issues/<hash>`).
2. `sre investigate <hash>`. The project must be connected to a repository on the AI SRE page; `sre status` shows which are.
3. It takes a few minutes. Follow it with `sre reports`: the result links the pull request or the GitHub issue. A failed or canceled investigation is not charged.
<!-- mcp -->
1. Find the hash with `list_exceptions`, or take it from the issue URL (`/issues/<hash>`).
2. `investigate_issue`, a write tool of the write server. The project must be connected to a repository on the AI SRE page; `get_ai_sre` shows which are.
3. It takes a few minutes. Follow it with `list_ai_sre_reports`: the result links the pull request or the GitHub issue. A failed or canceled investigation is not charged.
<!-- end -->

New issues are investigated on their own once AI SRE is on, so this is for older issues and for trying again.

#### Turn it on or off

Connecting GitHub on the AI SRE page turns AI SRE on for the organization's free bug fixes. Once they are used it stops until the add-on is turned on.

<!-- cli -->
- `sre enable` resumes AI SRE, or subscribes the add-on with the card the organization already has with Stripe. If it has none, nothing is charged and the result gives the AI SRE page's link, where a person adds a card. Pass that link on; never ask for card details.
- `sre disable` pauses it: no investigations and no Slack answers until it is turned back on. Billing stays set up.
<!-- mcp -->
- `set_ai_sre_enabled` with `enabled: true` (a write tool) resumes AI SRE, or subscribes the add-on with the card the organization already has with Stripe. If it has none, nothing is charged and the result gives the AI SRE page's link, where a person adds a card. Pass that link on; never ask for card details.
- `set_ai_sre_enabled` with `enabled: false` (a write tool) pauses it: no investigations and no Slack answers until it is turned back on. Billing stays set up.
<!-- end -->

#### Cap the bill

<!-- cli -->
`sre limit <dollars>` sets the most AI SRE may bill in a month. When it is reached, AI SRE stops until the next billing month. Use the amount the user gave; do not suggest one.

## Command mapping

| CLI (`traceway-write`) | MCP tool | Changes |
|---|---|---|
| `sre status` | `get_ai_sre` | Nothing |
| `sre reports [--page N --page-size N]` | `list_ai_sre_reports` | Nothing |
| `sre investigate <hash>` | `investigate_issue` | Starts a billed investigation |
| `sre enable` / `sre disable` | `set_ai_sre_enabled` | Turns AI SRE on (may start the add-on's subscription) or off |
| `sre limit <dollars>` | `set_ai_sre_monthly_limit` | The monthly maximum |
<!-- mcp -->
`set_ai_sre_monthly_limit` (a write tool) sets the most AI SRE may bill in a month. When it is reached, AI SRE stops until the next billing month. Use the amount the user gave; do not suggest one.
<!-- end -->
