# Incident actions


#### Someone got paged

1. `pages list` (status `active`) to find the page, then `pages show <id>` for the rule, subject and who was notified.
2. Investigate with the read tools. For an issue page, the page carries the exception hash: follow the debug flow.
3. When the user says they are on it: `pages ack <id>`. Escalation stops for everyone.
4. When the cause is fixed and confirmed: `pages resolve <id>`, with `--archive-issue` only if the user wants the issue archived too.

#### An alert is flapping during a known incident

1. `alerts list` to find the rule id and confirm it is the noisy one.
2. `alerts snooze <id> --minutes 60` (or as long as the user asks). The rule is muted and comes back on its own.
3. Tell the user when the snooze ends. Disable a rule only when the user wants it off until someone turns it back on.

#### Confirming a fix

1. `monitors run <id>` for the affected monitor.
2. Wait about one interval, then `monitors show <id>`: the latest run and whether the open incident resolved.
3. For an issue, `exceptions show <hash>` and check that no occurrence is newer than the deploy. Archive it only when the user agrees it is fixed.

#### Cleaning up issues after an incident

1. `exceptions list` over the incident and the time since, to find every issue the request could mean. Note `lastSeen` and the count of each.
2. An issue is a leftover only when it has stopped. One that still occurs is a live problem, whatever started it: leave it open and tell the user it is still happening.
3. When the request describes the issues instead of naming their hashes, and the matches are not all alike (one still occurs, one has another cause, one belongs to another service), show the list with what you would archive and what you would leave, and ask before archiving. See "When to ask before you change something".
4. `exceptions archive <hash>...` for the agreed hashes only. To confirm, run `exceptions list` again over the same range: the default list leaves archived issues out, so every agreed hash is gone from it and every issue you left is still there. `--include-archived` shows both kinds together and does not tell them apart.

#### Writing a post-mortem

1. Gather facts with the read tools: the incident window from `monitors show`, the issues and their first and last occurrences, the pages and who acknowledged them, the slow endpoints and the trace of a failing request.
2. Draft the document in markdown with these sections: Summary, Impact (who and how much, with numbers), Timeline (UTC, from first signal to resolution), Root cause, Resolution, Follow-up actions (each with an owner if known). Only state what the telemetry or the user confirmed, and mark open questions as open.
<!-- cli -->
3. Show the user the draft, with the open questions marked. Where all you have is one question to an operator, put the draft's substance in it (the summary, the impact, the timeline, the root cause and the resolution) so they can agree to what will be saved. When they asked for a saved post-mortem and agree with the draft, save it: `post-mortems create --title "..." --content-file draft.md --tag <tag> --incident <id>`.
4. Later edits: `post-mortems show <id>` first, then `post-mortems update <id> --content-file revised.md --expected-updated-at <updatedAt from that show>` with the full revised body. If someone edited it in between, the update fails with a conflict: show it again and reapply the change. `--unlink-incident` removes a wrong incident link.
<!-- mcp -->
3. Show the user the draft, with the open questions marked. Where all you have is one question to an operator, put the draft's substance in it (the summary, the impact, the timeline, the root cause and the resolution) so they can agree to what will be saved. When they asked for a saved post-mortem and agree with the draft, save it: `create_post_mortem {"title": "...", "content_md": "<the reviewed markdown>", "tags": ["<tag>"], "incident_id": <id>}`.
4. Later edits: `get_post_mortem {"id": "<id>"}` first, then `update_post_mortem {"id": "<id>", "content_md": "<the full revised body>", "expected_updated_at": "<updatedAt from that read>"}`. If someone edited it in between, the update fails with a conflict: read it again and reapply the change. `unlink_incident: true` removes a wrong incident link.
<!-- end -->

#### An endpoint is slow by design

1. Confirm with the user that the latency is accepted, and get the reason.
2. Check the current p95 with `endpoints list --search "<endpoint>"`.
<!-- cli -->
3. `endpoints mark-slow "<endpoint>" --offset-ms <a bit above p95> --reason "<why>"`. Raw percentiles do not change. Apdex and impact stop penalizing up to the offset.
<!-- mcp -->
3. `set_slow_endpoint {"endpoint": "<endpoint>", "offset_ms": <a bit above p95>, "reason": "<why>"}`. Raw percentiles do not change. Apdex and impact stop penalizing up to the offset.
<!-- end -->


<!-- cli -->
## Command mapping


Every `traceway` read command works in `traceway-write` (`exceptions list|show|occurrence`, `logs query`, `endpoints list|chart|show|slow`, `tasks show`, `ai-traces show`, `sessions show`, `traces show`, `metrics query`, `pages list|show`, `alerts list`, `monitors list|show`, `post-mortems list|show`). The write commands:

| Command | MCP tool | What it changes |
|---|---|---|
| `traceway-write exceptions archive <hash>... [--yes]` | `archive_exceptions` | Hides issues from the default list |
| `traceway-write exceptions unarchive <hash>... [--yes]` | `unarchive_exceptions` | Brings them back |
| `traceway-write pages ack <id>` | `acknowledge_page` | Stops escalation for a page |
| `traceway-write pages resolve <id> [--archive-issue]` | `resolve_page` | Closes a page, optionally archiving its issue |
| `traceway-write alerts enable <id>` / `disable <id>` | `set_notification_rule_enabled` | Turns a rule on or off |
| `traceway-write alerts snooze <id> --minutes N` | `snooze_notification_rule` | Silences a rule for N minutes; 0 clears |
| `traceway-write monitors run <id>` | `run_check` | Queues an immediate monitor run |
| `traceway-write post-mortems create --title T [--content-file F] [--tag X] [--incident N]` | `create_post_mortem` | New post-mortem |
| `traceway-write post-mortems update <id> [--title] [--content-file --expected-updated-at] [--tag] [--incident \| --unlink-incident]` | `update_post_mortem` | Edits only the flags passed. A new body needs the `updatedAt` it was based on |
| `traceway-write endpoints mark-slow <endpoint> --offset-ms N --reason R` | `set_slow_endpoint` | Accepted latency for an endpoint; 0 removes |

Every write command prints what it is about to do and asks for confirmation on a TTY. In scripts and agents pass `--yes` (or set `TRACEWAY_ASSUME_YES=1`) only after the user asked for that exact change. Output, flags, exit codes and error envelopes are the same as the read CLI: JSON when piped, `--fields` to trim, exit code 4 for auth and permission errors.

<!-- mcp -->
## Write tools

The write server has every read tool plus these:

| MCP tool | What it changes |
|---|---|
| `archive_exceptions` / `unarchive_exceptions` | Hides issues from the default list / brings them back |
| `acknowledge_page` | Stops escalation for a page |
| `resolve_page` | Closes a page; `archive_issue: true` also archives its issue |
| `set_notification_rule_enabled` | Turns a rule on or off |
| `snooze_notification_rule` | Silences a rule for `duration_minutes`; 0 clears |
| `run_check` | Queues an immediate monitor run |
| `create_post_mortem` | New post-mortem |
| `update_post_mortem` | Edits only the fields passed. A new body needs the `expected_updated_at` it was based on |
| `set_slow_endpoint` | Accepted latency for an endpoint; `offset_ms` 0 removes |

A write tool runs as soon as it is called: the MCP client's tool approval is the only confirmation, so call one only after the user asked for that exact change. A `forbidden` error is a permission decision, not a reason to retry another way.
<!-- end -->
