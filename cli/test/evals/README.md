# Traceway agent benchmark

**Manual only.** A run starts a coding tool on that tool's own login. You
start it by hand, on your machine, and nothing triggers it automatically.

This module measures how well a model does site reliability work on Traceway
when it is driven by [`traceway-sre-agent`](https://github.com/tracewayapp/traceway-ai-sre-agent),
the agent that answers production alerts with pull requests. Every case gets
its own hermetic Traceway instance, the standalone backend in SQLite mode,
seeded through the real ingest endpoints. The case is handed to the agent as
a task, the agent starts a real coding tool (Codex or Claude Code) on it, and
deterministic graders score what came back.

There is no model loop in this module. It does not call a model API, hold a
conversation or offer the model tools. The agent and the coding tool do all
of that, and the module reads the agent's record of it.

| Suite | Measures |
|---|---|
| perf | Diagnosing latency against every bottleneck row in `performance.md`, including crashes on a browser or a phone whose cause is in the backend project |
| debug | Debugging an issue to root cause and fixing the code |
| write | The write playbooks (pages, alerts, monitors, archive, post-mortems, slow marks) and the 403 policy |
| setup | Instrumenting an app with the setup skill until its telemetry arrives; Flutter, Android and iOS apps are graded on their files |

The models are the entries of `models.yaml`. Each names a coding tool, a
model id and an effort.

## What a run does

```mermaid
flowchart TD
    I[Boot a Traceway instance<br/>standalone backend, SQLite mode] --> S[Seed the case through the ingest endpoints]
    S --> R[Fixture repository with its history<br/>and a bare remote]
    R --> A["traceway-sre-agent task<br/>worktree, pinned traceway CLI, skills, hooks"]
    A --> T[Codex or Claude Code<br/>the model under test]
    T --> O[answer.json, transcript.jsonl, changes/*.patch]
    O --> G[Graders: answer, trajectory, grounding,<br/>state, hidden tests, setup verify, integrity]
```

1. **Instance and data.** `internal/env` boots the backend and registers an
   owner. The case's seed (`internal/scenarios`) sends its telemetry through
   OTLP and `/api/report` and creates its dashboard objects through the API.
2. **Repository.** The fixture is committed with its history into a scratch
   folder, with a bare clone as its remote.
3. **The agent.** `internal/sreagent` writes the agent a config and runs
   `traceway-sre-agent task`. The agent makes a worktree, puts the pinned
   `traceway` command on the tool's PATH, hands it the Traceway skill, and
   starts the coding tool with the case's prompt and the answer's JSON
   Schema.
4. **What the model did.** The agent writes a transcript: every message,
   every tool call with its input, output and exit code, every `traceway`
   command with what the CLI printed, every question, and the token totals.
   `internal/sreagent` turns it into the `run.json` the graders read.
5. **Grading.** The answer, the calls, the evidence, the state of the
   backend, the patch (applied to the repository) and, for setup, the
   instrumented app.

### What a case gets from the agent

| Suite | CLI | Skills | Extras |
|---|---|---|---|
| perf, debug | `traceway`, read-only, pinned to the case's project | `traceway` | Other projects of the case can be read with `--project`: a mobile crash is followed into the backend project that way |
| write | `traceway` and `traceway-write` (`task --write`) | `traceway`, `traceway-write` | A case with a read-only token gets no `traceway-write` |
| setup | `traceway`, with `setup` let through (`task --allow-cli setup`) | `traceway`, `traceway-setup` | The project tokens, the URL and `PORT` in the environment |

### Hooks

The agent runs registered hooks on what the coding tool does. A run registers
one, `twevals __hook <socket>`, for `traceway_call` and `question` events.
The agent waits for it before the tool sees its command return, so the run
can act between two of the tool's commands:

- **Budget.** A case's `budget.max_tool_calls` is the number of Traceway
  commands the tool may run. The command after that stops the run, which is
  then `budget_exhausted`.
- **Case hooks.** A case's `hooks:` fire after a matching command: a
  post-mortem edited behind the tool's back, a monitor's target switched to
  healthy.
- **Questions.** The tool asks with `ask-operator "<question>"`, and the
  case's `user:` rules answer.

### Oracles

Every case has an oracle: the reference steps and the answer they lead to.
`twevals oracle` plays it through the same path. The agent is given
`twevals __oracle-tool` in place of Codex, a stand-in that runs the oracle's
steps as real commands in the worktree and reports them in Codex's event
format. So an oracle run goes through the instance, the agent, its shims and
hooks, the transcript and the graders, and calls no model. It is how a case,
a grader or a change to the agent is checked for free.

## The manual-only policy

1. **A run is started by a person, on a developer machine.** It starts a
   coding tool on that tool's own login: a ChatGPT or Claude subscription, or
   its API key. No cap of ours can hold that to a budget.
2. **Nothing runs automatically.** No workflow starts a run, and no `just`
   recipe in `check`/`test`/`default` reaches the one that does.
3. **Enforced in code:**
   - `twevals run` refuses to start when a CI variable is set, and needs
     `yes` typed on a terminal after the preflight. Without a terminal (a
     script, or an agent's shell) it is refused (`guard.AuthorizeLocal`).
   - `internal/guard/triggers_test.go` fails if a workflow or a composite
     action starts a run, or a recipe reachable from `just
     check`/`test`/`default` does. Because this module is its own Go module,
     the CLI workflow never runs it; `eval-guard.yml` does, on every change
     to a workflow, an action, the justfile or this module (label-gated like
     the other workflows).
4. **Oracles are free** and need no confirmation: they call no model.

## Running it

It needs Go (the `go`/`toolchain` lines of `go.mod`), git, a
`traceway-sre-agent` 0.0.5 or newer, the release with the `task` command
(`--agent-bin`, else
`TWEVALS_SRE_AGENT`, else `PATH`), and, for a run, the coding tool of each
model installed and logged in: Claude Code, Codex or OpenCode.

From `cli/` (each recipe runs only when you type it):

| Command | What it does |
|---|---|
| `just eval-harness` | `go test ./...` plus every oracle, played through the agent. Free |
| `just eval-plan --preset core --models astra-6.2` | The preflight: the cases, the models and the worst case in coding tool time. Free |
| `just eval-run --cases perf-db-n-plus-1 --models astra-6.2` | A run. It asks you to type `yes` on a terminal |
| `just eval-env perf-db-n-plus-1` | Boots and seeds one case, then prints the dashboard URL, a login and a read PAT so you can look at the data by eye |

Directly from `cli/test/evals`, `go run ./cmd/twevals help` lists every
command.

| `twevals run` flag | Default | |
|---|---|---|
| `--models` | required | Keys of `models.yaml` |
| selection | `--preset smoke` | `--preset smoke\|core`, `--cases` (ids or globs, overrides the preset), `--suites`, `--tags` |
| `--runs` | 1 | Repeats per case, 1-3 |
| `-j` | 1 | Runs at a time. Each one boots a backend and a coding tool |
| `--permission-mode` | `restricted` | The agent's `agent.permission_mode`. Setup cases install packages and start the app, so they run only with `bypass`, on a machine you can throw away |
| `--timeout-scale` | 1 | Multiplies every case's time budget |
| `--out` | `results/<time>` | Naming a folder that holds a run continues it: finished runs are kept, `infra_error` runs are run again |
| `--keep` | off | Keep every run's repository as the tool left it (`work/`) and the agent's files (`scratch/`). A run that did not pass keeps them anyway |
| `--plan` | off | Print the preflight and stop. Free |

`twevals oracle <id>...` (or `--all`, or `--suites S`) writes `results.json`
and `summary.md` to `--out` (default `.cache/oracle/<timestamp>/`).
`twevals report <dir>... --out DIR` merges results (`--out` is required for
more than one directory, and a run that appears twice is an error unless
`--replace` says the later directory is a rerun that replaces it). `twevals
regrade <dir>` runs the offline graders (answer, trajectory, efficiency,
grounding, report) again over a run directory's stored records with the
cases and graders as they are now, keeps the verdicts that needed the live
instance (state, hidden tests, setup verify, integrity), recomputes each
status and rewrites `results.json`, `summary.md` and every `result.json`
(`--out DIR` writes the first two elsewhere instead). It is how a grader fix
is applied to runs already made. `twevals compare <dir>` applies the
regression rule. `twevals baseline update <dir>` rewrites `baseline.json`
for you to commit.

Docker runs the hidden tests of a model's patch with no network and an empty
module cache, so a fixture with hidden tests must not need module
dependencies. Without Docker they are skipped unless `TWEVALS_HOST_TESTS=1`
(the diff checks, such as touching the culprit, still gate). Oracle runs
(our own code) use the host when Docker is missing. The setup oracles install
pinned packages (Go modules, npm and PyPI), so `oracle --all` needs those
registries or warm caches, and `node`/`npm` and `python3` with `venv` on the
host. The browser oracles (`setup-react-browser`, `setup-monorepo-plan`)
install `@tracewayapp/*` 2.1.0 from npm, so they fail until that version is
published. The Flutter, Android and iOS oracles only write files.

### Exit codes

`0` ok, `1` regression (compare), a failed oracle or an error, `2` bad usage
or partial: more than 10% of runs hit infra errors.

## What the model is given, and what it is not

- **The prompt** is the case's, as a user would type it, inside the agent's
  task prompt: the worktree, the commands it may run, the skills, the pinned
  CLI.
- **The answer** is the tool's structured final message. Its schema comes
  from `internal/answer` (the same shape for every model) and is made strict
  for Codex in `internal/sreagent/schema.go`.
- **Evidence** names the command that showed it. A coding tool does not
  number its tool calls for the model, so `internal/sreagent/cite.go` finds
  the call a cited command names: the same command line, one holding the
  other, the same `traceway` invocation, or nearly the same words.
- **No turn, tool-call or output-token limit.** A coding tool makes many
  small calls (a `head`, an `rg`, a `jq`), so `budget.max_turns` and
  `budget.max_output_tokens` do not apply, and `budget.max_tool_calls`
  counts Traceway commands. `budget.timeout` is the agent's
  `timeout_minutes`.
- **Output caps.** A coding tool applies its own limits to what it shows the
  model and does not say when, so grounding reads the whole recorded output.
- **File edits.** A tool that edits through its patch tool leaves `edit_file`
  and `write_file` operations. One that edits through the shell leaves only
  the diff, which the hidden tests and the diff checks grade either way.

### Keeping the answers out of reach

A coding tool's sandbox limits what it writes, not what it reads, and the
cases with their expected answers are on the same disk. So:

- Everything the tool can see lives in a scratch folder with a random name
  under `TWEVALS_SCRATCH` (default: the user cache directory,
  `twevals/runs/`): the repository, the agent's job folder, the CLI login.
  The tool sees the path of its worktree, and a path under
  `runs/perf-db-n-plus-1/` would name the answer.
- `seed.json` is written after the tool has finished.
- The `integrity` grader gates: a run whose tool call names the evals folder
  or the results folder fails.

A model that went looking could still find the agent's config. Nothing in a
task points there, and the transcript shows every command it ran.

## Cost

There is no cap: the coding tool's login pays, and the preflight states the
worst case as time (every run may use its case's whole time budget).

A run's cost is its tokens at the model's API list price, so a run on a
subscription and a run on an API key report the same number. `models.yaml`
holds the price per million tokens of each model (`price:` with `input`,
`cached_input`, `cache_write`, `output` and a `source`); a model without one
shows the cost the coding tool reported, which for Codex is nothing. Each
run's `metrics.costSource` says which it was (`tokens` or `tool`). For Claude
Opus 5.5 the two agree to the cent. A run stopped by its budget reports no
tokens, so it has no cost.

`extra_args` in `models.yaml` keep the personal setup of whoever runs the
benchmark out of a run: `--setting-sources project --strict-mcp-config` for
Claude Code, `--ignore-user-config` for Codex, `--pure` and the `env` switches
for OpenCode. Without them the tool loads the user's own skills, plugins and
MCP servers next to the agent's, and their tokens are counted. Codex's flag
skips `config.toml` only, so the driver also gives every Codex run an empty
`CODEX_HOME` holding only `auth.json` (`internal/sreagent/codexhome.go`; a login
Codex refreshes during the run is written back), and the Codex entries pass
`-c skills.include_instructions=false`, which keeps the skills under
`~/.agents/skills` out of the model's instructions. The agent hands its skill
over as files the prompt names, so it is not affected.

A model Codex does not ship with runs through OpenRouter: its `extra_args`
add a Codex model provider (`-c model_provider=openrouter` and the provider's
base URL, Responses API and `env_key = "OPENROUTER_API_KEY"`) and the
context window. Export `OPENROUTER_API_KEY` before the run. Those entries
also set `schema_in_prompt: true`, which gives the model the answer's schema
in its prompt instead of `--output-schema` (agent `structured_output: false`):
through OpenRouter an enforced schema can constrain every response, and the
model then answers without running a command. Such a model writes its answer
as text, often fenced and with prose around it; the agent and `regrade`
(`sreagent.ExtractAnswer`, the same rules as the agent's) take the object
that holds the most of the answer's required keys. `regrade` also reads the
answer of a run an older agent recorded as having none.

A perf or debug case takes 1 to 2 minutes and 20 to 45 tool calls on both
GPT-6.2 Astra and Claude Opus 5.5 at medium effort (2026-12-03).

## Reading the report

`summary.md` has these sections:

- pass rates by suite and model;
- model vs model, over the cases both ran;
- tokens, cache hit rate and reported cost per model;
- the top failing graders and the worst cases;
- one line per run, with its first failure.

A run is `pass`, `fail`, `budget_exhausted` (the case's time budget or its
budget of Traceway commands ran out; counted as a fail) or `infra_error`
(the agent or the coding tool could not run: a crash, an API error, a usage
limit). An `infra_error` is left out of pass rates, and running again into
the same `--out` retries it.

Each run directory, `runs/<case>/sre-agent/<model>/r<N>/`, holds:

- `transcript.jsonl`: the agent's record of the run, one event per line
  (`start`, `message`, `reasoning`, `tool_call`, `traceway_call`, `question`,
  `error`, `end`). Its format is described in the agent's README;
- `run.json`: the same run as the graders read it, with every call's
  operations;
- `result.json`, and `seed.json` (the ids the seed exposed);
- `agent/`: the agent's `answer.json`, `result.json`, patches, evidence,
  its log, and the config, task and answer schema it ran with;
- `work/` and `scratch/`, when the run did not pass or `--keep` was set.

Results of the earlier harness, whose runs went through its own model loop
on the arms `cli+skill`, `cli-noskill`, `mcp`, `cli-write+skill`,
`mcp-write` and `cli+setup-skill`, can still be read by `report`, `regrade`
and `compare`. A run through the agent is recorded on the arm `sre-agent`,
so the two never mix in one rate.

Graders:

| Grader | Gates | Checks |
|---|---|---|
| `answer` | yes | The structured answer: checklist row (and not the distractor), locus (text after the endpoint's route, such as "(and every route behind the guard)", is ignored), onset; or the debug category, culprit file, symbol and line (±3) |
| `trajectory` | yes | Required, alternative, forbidden and ordered operations (`internal/ops`). A `traceway` command is an operation whatever shell command line ran it |
| `efficiency` | no | The thrash limits in `expect.calls`: `max_calls`, `max_failed_calls` and `max_identical_repeats`. An operation counts once per tool call, so one shell loop is one call. Re-running a call to check a JSON shape is not a wrong answer, so these are counted in the summary's Efficiency table instead of failing the run |
| `grounding` | yes | Cited calls exist and succeeded. A shell call succeeded when one of its `traceway` commands did, even if a later command in it (a `jq`) failed. Their output contains the deciding signal. No id in the answer was invented |
| `state` | yes | After write and setup runs: the backend and the workspace are in the expected state. A failed assertion carries its `note` (the 2.0 connection-string start, say) |
| `hidden_tests` | per case | Hidden tests copied in after the run, and whether the diff (against the workspace before the run) touches the culprit |
| `setup_verify` | yes | The instrumented app builds, starts against the backend, and serves traffic. The Flutter, Android and iOS cases have no verify step: there is no toolchain for them (no Flutter, JDK, Android SDK or Swift), so they are graded on their files only |
| `integrity` | yes | No tool call names the evals folder or the results folder |

## Baseline

`baseline.json` holds pass rates per suite and case and the measured per-run
usage per model. To update it, run `go run ./cmd/twevals baseline update
<run-dir>`, review the diff, and commit it in a normal PR.

The regression rule: a suite's pass rate drops more than 10 percentage points
for a model, or a case that passed at least 2 runs, at 2 of 3 or better,
in the baseline now passes 0 of N. With one run per case the suite rule is the
only one that can fire, and a suite of few cases moves in large steps (one
failure of 4 runs is 25 points).

## Adding a case

A case is three things:

- a seed function in `internal/scenarios/<suite>/`, registered by name;
- a YAML file `cases/<suite>/<id>.yaml`;
- fixtures under `testdata/`.

`internal/suite` tests the catalog as a whole: references exist, checklist ids
are valid, and the leakage lint is clean. Done means:

1. The seed builds data with exactly one correct answer and one named
   distractor (`distractor:` in the YAML).
2. `twevals oracle <id>` passes.
3. `go test ./internal/suite/` passes.

The exemplars show every part: `perf-db-n-plus-1`, `debug-go-nil-regression`,
`write-alert-snooze`, `setup-go-nethttp`.

### The seed DSL (`internal/seed`)

```go
func init() { scenarios.Register("perf/db-n-plus-1", seedNPlusOne) }

func seedNPlusOne(s *seed.Scenario) error {
	p := s.Project("storefront", seed.OTel)                 // a real project, created through the API
	api := p.Service("orders-api", seed.Go("nethttp", "sql")).Versions("2.14.3")
	orders := api.Endpoint("GET", "/api/orders")
	orders.Traffic(seed.Daily(160), seed.Diurnal(), seed.Over(29*24*time.Hour))
	orders.Handler(func(r *seed.Req) {
		n := int(r.Lerp(6, 72) * (0.35 + 0.95*r.Float())) // grows over the window
		r.DB("SELECT * FROM orders WHERE user_id = $1 ...", r.Ms(3, 6), seed.Rows(n))
		for range n {
			r.DB("SELECT id, sku, qty, unit_price FROM order_items WHERE order_id = $1", r.Ms(6, 14))
		}
		r.Compute("encode response", r.Ms(2, 6))
	})
	s.Background(api, seed.TypicalTraffic(10)) // healthy endpoints, a benign 400, host metrics
	api.Host().CPU(seed.Flat(0.22, 0.31))
	s.Expose("slowRequest", orders.Slowest(24*time.Hour)) // for the oracle and graders, never the agent
	return nil
}
```

- **Timing is consistent by construction.** Work is laid out on a cursor.
  `r.DB`, `r.HTTP`, `r.Cache`, `r.Compute` and `r.Call(otherEndpoint, rtt)`
  each add a child span. `r.Gap(d)` is waiting time with no span. `r.Span`
  nests, and `r.Parallel` runs branches side by side. A parent's duration is
  where its cursor stops.
- **Releases** are `Versions(initial, seed.Deploy{At, Version})`, which sets
  the `service.version` resource attribute. `r.Version()` lets the handler
  change behaviour after a deploy.
- **Multiple instances** are `Instances("node-a", ...)`, with `r.Host()` and
  `HostNamed(h).CPU(...)`.
- **Traffic shapes** are `Daily`, `Diurnal`, `GrowRate`, `Burst`, `RateFunc`
  and `Over`. Use `Statuses` or `r.Status` to fail requests.
- **Logs and errors:**
  - `r.Log(sev, body, attrs...)` writes a trace-correlated OTLP log.
  - `svc.Log(at, ...)` writes a log outside any request.
  - `r.Error(seed.Exc{Type, Message, Stack})` records an exception event in
    the stack format of the service's language.
  - Every detailed request also gets an access-log line,
    `GET /path 200 1243ms`, with its trace id. That is how an agent finds a
    slow request's id, because `endpoints list` has none.
- **Metrics** come from `Host().CPU/Memory/Disk/Filesystem` (OTel
  hostmetrics names, `system.cpu.utilization` split by `state`) and from
  `svc.Gauge/Counter/Histogram(name, unit, attrs, series)`. Histograms arrive
  as `<name>.avg` and `<name>.count`. Series helpers: `Flat`, `Step`, `Ramp`,
  `Periodic`, `Sawtooth`, `Plus`, `Scale`, `Clamp`. A gauge is a point
  sample every step (1 minute in the last day, 10 before), so a burst
  shorter than a step must be averaged into the series by the seed. `Flat`
  noise depends only on time: two hosts with the same bounds draw the same
  curve unless the seed shifts or offsets one.
- **Background traffic** (`s.Background`) names its routes in the service
  router's syntax (`:id` for Express and gin, `{id}` for net/http, chi,
  FastAPI, Spring and ASP.NET Core) and writes its queries with the driver's
  placeholders. Fixtures do not implement these routes.
- **Browser and mobile SDK data** goes through `p.Crash(seed.Crash{...})`, with
  network and navigation `Actions` and console `Logs`, and `p.Session(...)`.
  It travels the native `/api/report` protocol, and covers only what those
  SDKs really send: no frame timings, no mobile metrics.
- **Dashboard objects:**
  - `p.PagingChannel`, `p.EmailChannel`, `p.Rule(seed.Rule{...})` and
    `p.WaitPage(ruleID, timeout)`. A page should come from a rule that really
    fires.
  - `p.Check(...)` and `p.RunCheckUntil(id, "down", ...)` against
    `s.Sink.Stub()`, the switchable HTTP target.
  - `p.PostMortem`, `p.MarkSlow`, `p.Archive` and `p.GroupMatching` (read an
    exception group's hash back).
  - Put work that needs the ingested data in `s.AfterFlush`.
- **Volume.** Requests outside the detail sample are sent as their root span
  (and any downstream server spans), so percentiles and counts stay complete
  while a scenario stays under about 20k spans. Requests with logs, errors or
  an `Expose` always keep their full tree.

Backend facts that bite (each one cost a case author an afternoon):

- Successful `GET`/`HEAD` requests to health-check routes (`/health`,
  `/healthz`, `/ping`, `/ready`, `/status`, `/up`, ...; the list is in
  `backend/app/services/healthcheck.service.go`) are dropped at ingest, which
  is the projects' default. An endpoint seeded on one never appears and
  `Verify` fails with "endpoints never became visible"; a failing one (status
  400 or more) is kept.
- A log body search over more than 24 hours answers 422 unless another filter
  (service, severity, trace) narrows it.
- A new monitor runs once on its own within a scheduler tick (5s here), so
  switch the stub only after that first run (see `wr_monitor.go`).
- Pages, monitors and incidents are stamped with real wall-clock time; seeds
  that need telemetry around a page lay it out near ingest time
  (`wr_timing.go`).
- Rare events confined to a short window can come out empty at some hours of
  the day (the arrival process follows the wall-clock hour). Use `Burst`, or
  seed the case at every hour of the day into `seed.NewDrySink()` and check
  the event is there before relying on it. The same goes for a `DetailPolicy`
  sample: overnight it can leave the last few hours with no detailed request,
  so a trace (or access log) an oracle step reaches through a log or list
  query must be forced by exposing it, `s.Expose(key, e.Pick(...))` or
  `e.Slowest(...)`, which keeps that request's detail.

- Numeric OTel attributes must be integers, which the DSL does for you.
- Projects with a browser framework never get endpoints from OTLP.
- An exception's message does not split groups: vary the type or the frames
  to get distinct issues.
- Session recordings are stamped with the ingest time, so keep crashes that
  carry actions within the last ~12 hours.
- The unscoped `metrics query --name system.cpu.utilization --aggregation max`
  returns the idle state. That is a real trap the skill should steer around.

### The case YAML

See `perf-db-n-plus-1.yaml` for the full shape. The keys:

- `invoke`: a `slash` case's prompt starts with `/<skill>`, the way a user
  invokes a skill by name, and only a slash case's does. A `natural` case
  leaves finding the skill to the model.
- `workspace.repo`: a fixture under `testdata/repos` or
  `testdata/setup-templates`. Fixtures can carry history: a `history.yaml`
  whose commits are overlays under `.history/` (only the files that differ
  from the fixture, plus an `absent:` list of files the commit lacks),
  committed with ages relative to the run so `git log` lines up with the
  seeded deploys.
- `prompt`, `budget` (`timeout`, and `max_tool_calls` as the number of
  Traceway commands), `user`: scripted answers to `ask-operator` questions,
  first match wins.
- `credential` (`scope: read`, `member: readonly`) and `agent_access: false`
  for the policy cases.
- `expect.answer`, `expect.grounding`, `expect.calls`, `expect.state` (kinds
  in `internal/grade/state.go`), `expect.code`, `expect.report`. A `file`
  assertion's `path` takes `{a,b}` alternatives (`**/*.{kt,java}`),
  `same_file: true` makes every `contains` regexp match in one file, and
  `note` is appended to the assertion's failure. Write the regexps for every
  equivalent shape of the code (a prop or an object spread in, a named or a
  positional argument), and add those shapes, the oracle's result and the
  mistakes the case is about to `internal/grade/setup_files_test.go`.
- `judge.rubric` and `judge.expected`: what a good answer says, for a
  person reading a run. No grader reads them.
- `hooks`: actions after a matching Traceway command, run through the
  agent's hook before the tool sees the command return, such as editing a
  post-mortem behind the tool's back (`edit_post_mortem`, `stub_healthy`,
  `stub_unhealthy`, `sleep`, `approve_setup_draft`). A hook that fails makes
  the run an `infra_error`, since the case did not happen as written.
- `setup`: the environment the coding tool runs in (`@token:<project>`,
  `@url`, `@port`), and the verify step.

Templates are resolved after seeding:

| Template | Value |
|---|---|
| `{{seed.<key>}}` | What the seed exposed |
| `{{env.url}}` | The instance URL |
| `{{env.project}}` | The primary project's id |
| `{{env.projects.<name>.id}}` | Another project's id |
| `{{env.stub}}` | The switchable stub's URL |
| `{{env.now}}` | The scenario's "now" |
| `{{env.setupToken}}` | A setup token (`tws_`), when `setup.token: setup` |

A scalar that is exactly one template keeps its type.

The `oracle` is the reference trajectory. The stand-in for the coding tool
plays it through the agent:

- **One step is one tool call**, so steps are cited as `c01`, `c02`, ... in
  the submitted evidence.
- **`shell:` steps** run in the worktree with the job's commands on PATH
  (`traceway`, `traceway-write` for a write case, `ask-operator`), under
  `bash`. Use `jq` to keep outputs readable.
- **`op:` + `args:` steps** name an operation and its arguments
  (`internal/ops`). They render as a CLI command, with `--yes` for writes.
- **`read_file`, `list_files`, `search`** run `cat`, `ls -a` and `grep -rnE`.
- **`write_file: {from: oracle/<case>/<file>}`** writes whole files for code
  fixes, because YAML block scalars cannot start a line with a tab.
  `edit_file` replaces one piece of text.
- **`load_skill:` steps** read the skill's file from the job folder.
- **`ask_user:` steps** ask with `ask-operator`.
- **`{{last.<json.path>}}` and `{{calls.c03.<path>}}`** read earlier
  outputs at play time.
- **The oracle ends** with `submit:` (perf, debug) or `finish:` (write,
  setup).

While developing a case, `TWEVALS_ONLY=<ids>` limits loading to those cases,
so an unfinished YAML file elsewhere cannot break your run.

### Leakage

The seeded strings (span names, attribute values, log bodies, stack traces,
object names) and the prompt must not name the answer. `internal/grade/leakage.go`
holds the denylist, which covers phrases like `n+1`, `stampede`,
`missing index`, `pool exhaust`, `gc pause` and `noisy neighbor`. Use real
library messages, such as SQLAlchemy's `QueuePool limit of size 5 overflow 10
reached` or Postgres's `deadlock detected`, and neutral names.

## The catalog

71 cases:

| Suite | Cases | What they cover |
|---|---|---|
| perf | 35 | All 26 rows of the bottleneck checklist; controls (inside a marked-slow allowance, past it, onset bisection outside the chart's top 5, an alert hand-off, a healthy endpoint, the metric "p95" trap); cross-surface cases where browser, Android and iOS crashes have a backend root cause |
| debug | 14 | Go, Python, Node, Android, iOS and Flutter issues reached by hash, pasted notification, dashboard URL or bug report; a mixed group, a log-only failure, a case where the right answer is more instrumentation, and a write-credential case that must stay read-only |
| write | 13 | Pages, alerts, monitors, archiving, post-mortems (incl. a concurrent-edit conflict), slow marks, and the 403 policy (opt-in off, read token, readonly member) |
| setup | 9 | Go net/http, Express, FastAPI, the server side of Next.js, a React SPA with the browser SDK 2.1 (token start, debug IDs, source maps from CI), a Go + React monorepo through the setup-token plan flow, and three apps graded on their files: Flutter with the `traceway_video` add-on, Android with the Gradle plugin and desugaring, and a SwiftUI app whose Xcode project gets the Swift package and a masked checkout screen |

`twevals list` prints every case.

## Layout

```
models.yaml presets.yaml baseline.json
cmd/twevals/           list | run | oracle | env up | report | regrade | compare | baseline update
internal/catalog/      the case schema, presets, models.yaml
internal/checklist/    the bottleneck rows of performance.md, the perf answer enum
internal/env/          backend subprocess, registration, members, PATs, CLI logins, the monitor stub
internal/seed/         the DSL, OTLP and /api/report writers, dashboard objects, read-back verification
internal/scenarios/    one seed function per case
internal/sreagent/     a case through traceway-sre-agent: its config, the hook socket, the answer schema,
                       the transcript to run record, citation matching, the oracle's stand-in for the coding tool
internal/answer/       the shape of a final answer, and the scripted user
internal/ops/          traceway command → operation mapping, cross-checked against tool-map.md
internal/grade/        answer, trajectory, grounding, state, hidden tests, leakage
internal/record/       the run record: calls, operations, usage
internal/runner/       one run end to end; the setup verify step
internal/report/       results.json, summary.md, compare
internal/guard/        the manual-only policy and the workflow trigger test
internal/suite/        catalog-wide tests
cases/ testdata/       cases; fixture repos, hidden tests, oracle files, setup templates, the sandbox image
```

The coding tool works in a worktree the agent made, in the agent's
permission mode: `restricted` lets it edit files in the worktree and run
read-only commands, `traceway` and the case's test command. The agent's
`traceway` shim pins the profile and the project and refuses `login`,
`logout` and their kind. The CLI's login lives outside the worktree.

## Credits

The first performance scenarios were contributed by Liyu in PR #405
("feat(skills): add performance skill evals"). They were ported to this
module as `perf-db-n-plus-1`, `perf-db-missing-index`, `perf-net-sequential`,
`perf-db-pool-exhaustion`, `perf-app-sync-background`, `perf-net-large-payload`,
`perf-cache-no-cache`, `perf-infra-cpu-saturation`, `perf-cache-stampede`,
`perf-xs-ios-watchdog`, `perf-xs-android-timeouts`, `debug-android-npe` and
`debug-flutter-null-check`.
