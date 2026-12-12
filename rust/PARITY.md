# Remaining parity checks

Run `./check.sh --report` in the Rust workspace to regenerate this file. The reference is the Go checkout in the same worktree. The separate LogQL branch is outside this inventory.

HTTP entries are controller routes without a successful direct call to both SQLite servers. Some have partial implementations or indirect coverage. CLI entries compare visible leaf commands. A passing route or a matching command name still needs checks for data, permissions, side effects, errors and limits. Root handlers, workers and embedded APIs need separate coverage.

## HTTP calls without a shared success (37)

- `GET /auth/callback/:provider`
- `GET /auth/providers`
- `GET /auth/start/:provider`
- `GET /dashboard`
- `GET /dashboard/overview`
- `GET /email-preview`
- `GET /email-preview/:template`
- `GET /health/deep`
- `GET /metrics/application`
- `GET /metrics/server`
- `GET /metrics/stats`
- `GET /organizations/:organizationId/overview/servers`
- `GET /visitor-paths`
- `POST /ai-conversations/conversation`
- `POST /ai-conversations/grouped`
- `POST /ai-traces/:traceId`
- `POST /ai-traces/grouped`
- `POST /ai-traces/trace`
- `POST /ai-users/grouped`
- `POST /auth/finish-setup`
- `POST /contact-methods/:id/resend-code`
- `POST /contact-methods/:id/verify`
- `POST /dashboards/import/grafana`
- `POST /organizations`
- `POST /organizations/:organizationId/overview/issues`
- `POST /otel/v1development/profiles`
- `POST /profiles/dimensions`
- `POST /profiles/flamegraph`
- `POST /profiles/grouped`
- `POST /profiles/ingest`
- `POST /profiles/labels`
- `POST /profiles/pprof`
- `POST /profiles/series`
- `POST /profiles/series/breakdown`
- `POST /profiles/top`
- `POST /profiles/types`
- `POST /stats`

## traceway commands missing from Rust help (0)


## traceway-write commands missing from Rust help (0)

