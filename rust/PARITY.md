# Remaining parity checks

Run `./check.sh --report` in the Rust workspace to regenerate this file. The reference is the Go checkout in the same worktree. The separate LogQL branch is outside this inventory.

HTTP entries are controller routes without a successful direct call to both SQLite servers. Some have partial implementations or indirect coverage. CLI entries compare visible leaf commands. A passing route or a matching command name still needs checks for data, permissions, side effects, errors and limits. Root handlers, workers and embedded APIs need separate coverage.

## HTTP calls without a shared success (11)

- `GET /auth/callback/:provider`
- `GET /auth/providers`
- `GET /auth/start/:provider`
- `GET /email-preview`
- `GET /email-preview/:template`
- `GET /visitor-paths`
- `POST /auth/finish-setup`
- `POST /contact-methods/:id/resend-code`
- `POST /contact-methods/:id/verify`
- `POST /dashboards/import/grafana`
- `POST /organizations`

## traceway commands missing from Rust help (0)


## traceway-write commands missing from Rust help (0)

