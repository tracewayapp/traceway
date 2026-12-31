# Write setup and permissions


<!-- cli -->
### 1. Install the write CLI

`traceway-write` is a separate binary with its own login, so a read-only `traceway` install can never be upgraded to write in place.

```bash
curl -fsSL https://cli.tracewayapp.com/install.sh | sh -s -- --write
traceway-write version
```

Prebuilt archives are on the [releases page](https://github.com/tracewayapp/traceway/releases) under `cli/vX.Y.Z` tags as `traceway-write_<version>_<os>_<arch>.tar.gz`. From source: `cd traceway/cli && go build -tags write -o bin/traceway-write ./cmd/traceway`.

### 2. Log in with write access

Ask the user to run the browser login themselves (in Claude Code: `! traceway-write login --url https://<instance>`). The approval page says the login asks for read and write access.

```bash
traceway-write login --url https://<instance>
```

For a headless login, open the menu under your name in the sidebar and select **Personal Access Tokens > New Token**. Choose **Read and write** (`tww_`, expires within 90 days). Pass the token on standard input.

```bash
printf '%s' "$TRACEWAY_WRITE_TOKEN" | traceway-write login --url https://<instance> --token-stdin
```

A read token (`twp_`) stored in `traceway-write` still cannot write: the server refuses every write with "This credential is read-only".

<!-- mcp -->
### 1. The write connection

Writes go through the write MCP server: `https://<instance>/mcp/write` over HTTP, where the client ran OAuth and the consent page asked for read and write access, or `traceway-write mcp` on stdio, which uses the host's `traceway-write` login. The plain `/mcp` server never exposes write tools, even to a write token. A read credential on the write server still cannot write: the server refuses every write with "This credential is read-only". The fix is to reconnect the server with a write credential (or a **Read and write** personal access token, prefix `tww_`, which expires within 90 days), never to retry.

<!-- end -->
<!-- cli -->
### 3. Organization opt-in
<!-- mcp -->
### 2. Organization opt-in
<!-- end -->

An organization owner or admin must turn on **Organization Settings > Agent Access > Allow agent writes**. Until then writes answer 403 "Agent write access is turned off for this organization". Do not try to work around it: tell the user who can turn it on.

<!-- cli -->
### 4. Select a project

```bash
traceway-write projects list
traceway-write projects use <project-id>
```

### MCP instead of the CLI

- Local stdio: `claude mcp add traceway-write -- traceway-write mcp` (uses the `traceway-write login`).
- Remote: add `https://<instance>/mcp/write` as an HTTP MCP server. The client runs OAuth and the consent page asks for read and write access, naming the approving account and, per organization, whether the login may write there. In Claude Code the user runs `claude mcp login traceway-write --no-browser` themselves: it prints the consent page's address, which opens on any device, and takes back the redirect URL the page shows after approval, so it also works over SSH. The plain `/mcp` server never exposes write tools, even to a write token.


<!-- mcp -->
### 3. Select a project

Pass `project_id` (from `list_projects`) to every tool. Without it a tool uses the server's default project, when the server has one.


<!-- end -->
## Operating with write access

Before an agent can make a change, three checks have to pass.

<!-- cli -->
1. **The credential.** Only write credentials can write: a `tww_` personal access token, a `traceway-write login`, or an MCP client connected to the `/mcp/write` server. A `twp_` token, a `traceway login` and the `/mcp` server are read only, whatever the person's role.
<!-- mcp -->
1. **The credential.** Only write credentials can write: a `tww_` personal access token, a `traceway-write` login, or an MCP client connected to the `/mcp/write` server. A `twp_` token, a read-only `traceway` login and the `/mcp` server are read only, whatever the person's role.
<!-- end -->
2. **The organization.** An owner or admin enables **Allow agent writes** in **Organization Settings > Agent Access**. If it is off, the server returns 403.
3. **The person.** Check the account's effective project role with `projects list` (`list_projects`). Archiving issues, changing alerts, running monitors, editing post-mortems and changing collection rules require project write access. A read-only member gets a 403 starting with “Your role in this project is read-only” for these actions.

Any member can acknowledge and resolve pages, create overrides and manage their own contact methods, notification chains and read tokens. Managing status pages, teams, schedules and escalation policies requires an organization owner or admin.

The organization's **Agent activity** log records accepted writes and writes refused because the organization disabled agent access. Each entry identifies the account, credential, project and result.

