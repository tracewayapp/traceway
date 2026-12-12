# Remaining parity checks

Run `./check.sh --report` in the Rust workspace to regenerate this file. The reference is the Go checkout in the same worktree. The separate LogQL branch is outside this inventory.

HTTP entries are controller routes without a successful direct call to both SQLite servers. Some have partial implementations or indirect coverage. CLI entries compare visible leaf commands. A passing route or a matching command name still needs checks for data, permissions, side effects, errors and limits. Root handlers, workers and embedded APIs need separate coverage.

## HTTP calls without a shared success (90)

- `DELETE /organizations/:organizationId/incidents/:incidentId`
- `DELETE /organizations/:organizationId/incidents/:incidentId/updates/:updateId`
- `DELETE /organizations/:organizationId/invitations/:id`
- `DELETE /organizations/:organizationId/members/:userId`
- `DELETE /organizations/:organizationId/status-pages/:id`
- `DELETE /projects`
- `DELETE /slos/:id`
- `GET /auth/callback/:provider`
- `GET /auth/providers`
- `GET /auth/start/:provider`
- `GET /dashboard`
- `GET /dashboard/overview`
- `GET /email-preview`
- `GET /email-preview/:template`
- `GET /health/deep`
- `GET /invitations/:token`
- `GET /me/invitations`
- `GET /metrics/application`
- `GET /metrics/server`
- `GET /metrics/stats`
- `GET /oauth/client`
- `GET /organizations/:organizationId/incidents`
- `GET /organizations/:organizationId/incidents/:incidentId/updates`
- `GET /organizations/:organizationId/invitations`
- `GET /organizations/:organizationId/overview/counts`
- `GET /organizations/:organizationId/overview/monitors`
- `GET /organizations/:organizationId/overview/servers`
- `GET /organizations/:organizationId/settings`
- `GET /organizations/:organizationId/status-pages`
- `GET /organizations/:organizationId/status-pages/:id/incidents`
- `GET /password-reset/:token`
- `GET /slos`
- `GET /slos/:id`
- `GET /slos/breached-count`
- `GET /status/:slug`
- `GET /status/:slug/logo`
- `GET /visitor-paths`
- `POST /ai-conversations/conversation`
- `POST /ai-conversations/grouped`
- `POST /ai-traces/:traceId`
- `POST /ai-traces/grouped`
- `POST /ai-traces/trace`
- `POST /ai-users/grouped`
- `POST /auth/device/token`
- `POST /auth/finish-setup`
- `POST /contact-methods/:id/resend-code`
- `POST /contact-methods/:id/verify`
- `POST /dashboards/import/grafana`
- `POST /forgot-password`
- `POST /invitations/:token/accept`
- `POST /invitations/:token/accept-existing`
- `POST /logs/attribute-distribution`
- `POST /logs/attribute-series`
- `POST /me/invitations/:id/accept`
- `POST /oauth/approve`
- `POST /oauth/deny`
- `POST /oauth/register`
- `POST /organizations`
- `POST /organizations/:organizationId/incidents/:incidentId/updates`
- `POST /organizations/:organizationId/invitations`
- `POST /organizations/:organizationId/overview/incidents`
- `POST /organizations/:organizationId/overview/issues`
- `POST /organizations/:organizationId/status-pages`
- `POST /organizations/:organizationId/status-pages/:id/incidents`
- `POST /organizations/:organizationId/status-pages/:id/logo`
- `POST /otel/v1development/profiles`
- `POST /password-reset/:token`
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
- `POST /slos`
- `POST /slos/:id/series`
- `POST /slos/preview`
- `POST /spans/distribution`
- `POST /spans/series`
- `POST /stats`
- `PUT /notification-channels/:id`
- `PUT /notification-rules/:id`
- `PUT /organizations/:organizationId/incidents/:incidentId`
- `PUT /organizations/:organizationId/settings`
- `PUT /organizations/:organizationId/status-pages/:id`
- `PUT /projects`
- `PUT /slos/:id`

## traceway commands missing from Rust help (1)

- `mcp`

## traceway-write commands missing from Rust help (1)

- `mcp`
