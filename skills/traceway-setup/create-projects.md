# Create the Projects

Read this file for Step 3 of SKILL.md, once the user has confirmed the project map: it gets a setup token, submits the map as a setup plan the user approves on the Traceway website, and writes the approved tokens into the env files.

### 3a. Get a setup token (skip when the invocation carried one)

Branch on account state; ask only if the repository and conversation do not establish it:

- **Has a Traceway account** (with or without projects): "Open `<instance>/setup?mode=add` (Traceway Cloud: https://cloud.tracewayapp.com/setup?mode=add). Log in if prompted; you come back to the same page. It shows a setup token starting with `tws_` (if your organization had a setup proposal before, press **Generate New Token**; with several organizations, pick the one the projects belong to). Paste it here and keep the page open." The token expires in 6 hours; generating a new one revokes the previous one. In the dashboard the same page is the **Add Projects with Your Agent** button on the organization's Projects page. Never send an account that has projects to a plain `<instance>/setup`: without a pending proposal it redirects to the dashboard.
- **No account yet**: "Open `<instance>/register` (Traceway Cloud: https://cloud.tracewayapp.com/register). Step 1 creates your account and organization. On step 2, keep 'AI' selected; it shows a setup token starting with `tws_`. Paste it here and leave that page open: my proposal will appear there for your approval, and the projects show up live once you approve."

Do not have the user create projects in the web UI on this path, and do not proceed without the token.

### 3b. Write the plan file

Write `traceway-setup-plan.json` from the confirmed map, one entry per project, with the env wiring from Step 2:

```json
{
  "projects": [
    {"name": "Product Backend", "framework": "opentelemetry",
     "envFile": "backend/.env", "envVar": "TRACEWAY_BACKEND_TOKEN", "urlEnvVar": "TRACEWAY_URL"},
    {"name": "Product Web", "framework": "svelte",
     "envFile": "web/.env", "envVar": "PUBLIC_TRACEWAY_TOKEN",
     "deployment": {"platform": "Vercel",
       "instructions": "vercel env add PUBLIC_TRACEWAY_TOKEN production\n# paste: <token>"}},
    {"name": "Product iOS", "framework": "ios",
     "envFile": "ios/Traceway.xcconfig", "envVar": "TRACEWAY_TOKEN",
     "uploadTokenEnvVar": "TRACEWAY_UPLOAD_TOKEN"}
  ]
}
```

What the apply step writes for each entry:

- `envVar` gets the project token. On a server other than Traceway Cloud the same file also gets the server URL under `urlEnvVar` (default: `envVar` with `TOKEN` replaced by `URL`, `PUBLIC_TRACEWAY_TOKEN` gets `PUBLIC_TRACEWAY_URL`, `traceway.token` gets `traceway.url`); the backend entry above names it `TRACEWAY_URL`, which the exporter examples in Step 4 read. On Cloud no URL is added, because the SDKs default to it, and a URL variable already in the file is reset to `https://cloud.tracewayapp.com`.
- An entry with `envFormat: "connectionString"` gets one value instead: `envVar` holds `<token>@<server>/api/report`, on Cloud too, and no URL variable is written. The setup page fills the `<token>` placeholder of its `deployment` block with the same string.
- The server URL is the one the server reports for itself. When that names the same host as `$TRACEWAY_URL` with another scheme or path (a server behind a path prefix or a TLS proxy that does not set `APP_BASE_URL`), `$TRACEWAY_URL`, which just reached the server, is written instead (the server's `https` is never replaced by `http`).
- The apply step writes an upload token only when the server returns one and the plan specifies `uploadTokenEnvFile` or `uploadTokenEnvVar`. Without a separate file, it uses `envFile`. The defaults are `TRACEWAY_SOURCEMAP_TOKEN` for browser projects and `TRACEWAY_UPLOAD_TOKEN` for Flutter, Android and iOS. The same file gets `TRACEWAY_URL` on self-hosted instances. On Cloud, an existing URL is reset to Cloud.
- New OpenTelemetry and React Native projects need a separate step if the build uploads source maps. Open **Connection > Manual**, select **Node.js** for a backend, then find **Source Map Upload**. If the project has no token, select **Generate Upload Token**. Store it as `TRACEWAY_SOURCEMAP_TOKEN` in the build's CI secrets.
- An `.xcconfig` value stores `//` as `/$()/` (a bare `//` starts a comment there); a `.properties` file also takes dotted keys such as `traceway.token`; missing directories are created.

Rules: `framework` is one of the nine values from Step 2; every `envFile` and `uploadTokenEnvFile` must be untracked (create it and confirm it is gitignored first); `envVar` follows the naming rules of Step 2; an upload token never goes into a file the app bundles or a committed one, and never gets a public prefix (the server refuses `VITE_`, `NEXT_PUBLIC_`, `PUBLIC_` and the like); `deployment.instructions` uses the literal `<token>` (and `<url>`) placeholders, never a real value. Do not set `envFormat`: every current SDK, including React Native, starts from the bare token.

### 3c. Submit the plan and wait for approval (curl)

Use `curl` and `jq` directly for this step. Do NOT install the `traceway` CLI for it; nothing gets installed on this path. (Only if a `traceway` CLI is already installed whose `traceway setup apply --help` mentions `uploadTokenEnvFile` is `printf '%s' "$TRACEWAY_SETUP_TOKEN" | traceway setup apply --url "$TRACEWAY_URL" --plan traceway-setup-plan.json --token-stdin` an equivalent one-step alternative; an older CLI writes the wrong form.) If `jq` is unavailable and cannot be installed, use the manual fallback (3e).

Export the credentials first; setup tokens may transit chat, so this is fine:

```bash
export TRACEWAY_URL="<instance>"          # no trailing slash
export TRACEWAY_SETUP_TOKEN="tws_..."
```

Validate the token and show the organization (this response carries project names only, safe to display); keep its `organizationId` for the review link:

```bash
curl -s -w '\nHTTP %{http_code}\n' -H "Authorization: Bearer $TRACEWAY_SETUP_TOKEN" \
  "$TRACEWAY_URL/api/setup/session"
```

Submit the plan as a draft:

```bash
curl -s -w '\nHTTP %{http_code}\n' -X PUT \
  -H "Authorization: Bearer $TRACEWAY_SETUP_TOKEN" -H 'Content-Type: application/json' \
  --data-binary @traceway-setup-plan.json "$TRACEWAY_URL/api/setup/plan"
```

`200 {"status":"pending"}` means the draft is up; tell the user: "Review the proposal on the Traceway page you have open (or `<instance>/setup?mode=add&organizationId=<organizationId>`) and press **Approve Setup**." A `422` is a validation message: fix the plan and resubmit. A `401` means the token is invalid or expired: ask the user for a fresh one from `<instance>/setup?mode=add` (**Generate New Token**).

Then wait for the decision with the script below. The script exists because the decision response carries the project and upload tokens: values must flow API to env file without ever reaching stdout, your context, or the chat. Write it to `traceway-setup-wait.sh` exactly as given and run `sh traceway-setup-wait.sh`. Never fetch `GET /api/setup/plan` directly, and never read the env files it writes.

```sh
#!/bin/sh
# Waits for approval and writes runtime and upload credentials to the planned files.
# Self-hosted setups include the server URL. Cloud resets an existing URL and
# leaves it out of new files. envFormat connectionString gets <token>@<server>/api/report.
# Prints statuses and names only.
set -eu
PLAN=${1:-traceway-setup-plan.json}
AUTH="Authorization: Bearer ${TRACEWAY_SETUP_TOKEN:?}"
URL=${TRACEWAY_URL:?}
URL=${URL%/}
CLOUD=https://cloud.tracewayapp.com
deadline=$(($(date +%s) + 1800))
while :; do
  resp=$(curl -s -H "$AUTH" "$URL/api/setup/plan")
  status=$(printf '%s' "$resp" | jq -r '.status // "error"')
  case "$status" in
    approved) break ;;
    rejected)
      echo "rejected: $(printf '%s' "$resp" | jq -r '.reason // "(no reason given)"')"
      exit 2 ;;
    pending|none) ;;
    *) echo "unexpected response, the setup token may have expired"; exit 1 ;;
  esac
  if [ "$(date +%s)" -ge "$deadline" ]; then
    echo "timed out waiting for approval; rerun when the user is ready"
    exit 3
  fi
  sleep 3
done

# write_var FILE KEY VALUE: replaces KEY=... (or "export KEY=...") in place or
# appends it; the value travels through the environment, never argv or stdout.
write_var() {
  case "$1" in *.xcconfig) v=$(printf '%s' "$3" | sed 's#//#/$()/#g') ;; *) v=$3 ;; esac
  case "$1" in *.properties) sep='=:' ;; *) sep='=' ;; esac
  dir=$(dirname "$1"); mkdir -p "$dir"
  tmp=$(mktemp "$dir/.tmp-env-XXXXXX")
  touch "$1"
  K=$2 V=$v S=$sep EXISTING_ONLY=${4:-} awk '
    { line = $0; sub(/\r$/, "", line); rest = line
      sub(/^[ \t]*/, "", rest); sub(/^export[ \t]+/, "", rest)
      if (index(rest, ENVIRON["K"]) == 1) {
        tail = substr(rest, length(ENVIRON["K"]) + 1)
        property = ENVIRON["S"] == "=:" && (tail == "" || tail ~ /^[ \t\f]/)
        sub(/^[ \t]*/, "", tail)
        if (property || (tail != "" && index(ENVIRON["S"], substr(tail, 1, 1)) > 0)) {
          print substr(line, 1, length(line) - length(rest)) ENVIRON["K"] "=" ENVIRON["V"]; done = 1; next
        }
      }
      print }
    END { if (!done && !ENVIRON["EXISTING_ONLY"]) print ENVIRON["K"] "=" ENVIRON["V"] }' "$1" > "$tmp"
  mv "$tmp" "$1"
}
url_var_for() {
  case "$1" in
    *TOKEN) printf '%sURL' "${1%TOKEN}" ;;
    *token) printf '%surl' "${1%token}" ;;
    *.*) printf '%s.url' "$1" ;;
    *) printf '%s_URL' "$1" ;;
  esac
}
host_of() { h=${1#*://}; printf '%s' "${h%%/*}"; }

i=0
n=$(jq '.projects | length' "$PLAN")
while [ "$i" -lt "$n" ]; do
  field() { jq -r ".projects[$i].$1 // empty" "$PLAN"; }
  name=$(field name); framework=$(field framework)
  envfile=$(field envFile); envvar=$(field envVar); format=$(field envFormat)
  urlvar=$(field urlEnvVar); ufile=$(field uploadTokenEnvFile); uvar=$(field uploadTokenEnvVar)
  project=$(printf '%s' "$resp" | jq -c --arg n "$name" '[.projects[] | select(.name == $n)][0] // empty')
  if [ -z "$project" ]; then
    echo "$name: missing from the approved plan"
    i=$((i + 1)); continue
  fi
  pstatus=$(printf '%s' "$project" | jq -r '.status')
  inst=$(printf '%s' "$project" | jq -r '.backendUrl // empty'); inst=${inst%/}
  if [ -z "$inst" ] || { [ "$inst" = "$CLOUD" ] && [ "$URL" != "$CLOUD" ]; }; then inst=$URL; fi
  # A server without APP_BASE_URL reports scheme://host: keep the URL that reached it.
  if [ "$(host_of "$inst")" = "$(host_of "$URL")" ]; then
    case "$inst $URL" in "https://"*" http://"*) ;; *) inst=$URL ;; esac
  fi
  [ -n "$urlvar" ] || urlvar=$(url_var_for "$envvar")
  wroteurl=
  msg="$name: $pstatus"
  if [ -n "$envfile" ] && [ -n "$envvar" ]; then
    token=$(printf '%s' "$project" | jq -r '.token')
    if [ "$format" = connectionString ]; then
      write_var "$envfile" "$envvar" "$token@$inst/api/report"
    else
      write_var "$envfile" "$envvar" "$token"
      if [ "$inst" = "$CLOUD" ]; then
        write_var "$envfile" "$urlvar" "$inst" existing
      else
        write_var "$envfile" "$urlvar" "$inst"; wroteurl=1
      fi
    fi
    msg="$msg, wrote $envvar${wroteurl:+ and $urlvar} to $envfile"
  fi
  utoken=$(printf '%s' "$project" | jq -r '.sourceMapToken // empty')
  if [ -z "$ufile" ] && [ -n "$uvar" ]; then ufile=$envfile; fi
  if [ -n "$utoken" ] && [ -n "$ufile" ]; then
    if [ -z "$uvar" ]; then
      case "$framework" in
        react|svelte|vuejs|jquery|nextjs) uvar=TRACEWAY_SOURCEMAP_TOKEN ;;
        *) uvar=TRACEWAY_UPLOAD_TOKEN ;;
      esac
    fi
    write_var "$ufile" "$uvar" "$utoken"
    msg="$msg, wrote $uvar to $ufile"
    ukey=TRACEWAY_URL
    case "$ufile" in *.properties) case "$envvar" in *.*) ukey=$urlvar ;; esac ;; esac
    if [ -z "$wroteurl" ] || [ "$ufile" != "$envfile" ] || [ "$ukey" != "$urlvar" ]; then
      existing_only=
      if [ "$inst" = "$CLOUD" ]; then existing_only=existing; fi
      write_var "$ufile" "$ukey" "$inst" "$existing_only"
    fi
  elif [ -n "$utoken" ]; then
    msg="$msg, upload token on the Connection page"
  fi
  echo "$msg"
  i=$((i + 1))
done
echo "done: deployment credentials and unwritten upload tokens are on the Traceway page the user has open ($URL/setup?mode=add)"
```

Env files the script creates come out mode 0600 via mktemp. Failure handling:

- **Rejected (exit 2)**: the script prints the user's rejection reason. Revise the map with the user, update the plan file, submit again (a new PUT replaces the pending draft), and rerun the wait script. Already-approved projects are matched by name, never duplicated.
- **Expired or invalid token (401 / exit 1)**: ask the user for a fresh token from `<instance>/setup?mode=add` (**Generate New Token**), re-export it, resubmit, rerun.
- **Timeout (exit 3)**: resubmit and rerun when the user is ready; it is safe.

Delete the plan file and `traceway-setup-wait.sh` after a successful apply; they hold no secrets but they are setup litter.

### 3d. Confirm and handle deployment credentials

On approval the Traceway page celebrates and lands the user on the new project's dashboard, which doubles as the confirmation that the projects exist. Before that, the page shows **Next Steps** panels: "Deployment Credentials" for every project with a `deployment` block (the exact command with the real values), and "Upload Tokens" for every upload token the plan did not ask to have written (with the variable the release build reads). Walk the user through both before they continue. The panels stay reachable at `<instance>/setup?mode=add&organizationId=<organizationId>` (the link `traceway setup apply` prints) until the next proposal is submitted in that organization. Never relay those values through chat; later, each project's Connection page carries its project token and upload token.

### 3e. Manual fallback

When the user prefers clicking, `curl` or `jq` is unavailable, or apply keeps failing, follow `dashboard-project-setup.md`: the user creates each project in the dashboard UI and puts the tokens straight into their env files or secret store. On this path the old rule applies in full: project tokens never transit chat.

**Upload tokens: the uploaders read fixed variable names.** `traceway-sourcemaps` reads `TRACEWAY_SOURCEMAP_TOKEN`, `dart run traceway:upload_symbols` and the iOS dSYM script read `TRACEWAY_UPLOAD_TOKEN`, and the Android Gradle plugin takes `uploadToken` (and `url`) from the build script, which reads `TRACEWAY_UPLOAD_TOKEN` (and `TRACEWAY_URL`; see `android.md`). Every uploader sends to Traceway Cloud unless `TRACEWAY_URL` (or `--url`) names a self-hosted server; a blank value counts as unset. Either name the CI secret exactly that, or keep a component-specific secret and pass it explicitly:

```bash
traceway-sourcemaps --token "$TRACEWAY_WEB_UPLOAD_TOKEN" --directory ./dist   # + --url "$TRACEWAY_URL" for a self-hosted server
```

Inventing a name like `TRACEWAY_WEB_UPLOAD_TOKEN` and then calling the uploader with no `--token` fails at release time, not at setup time, so make the choice explicit in the CI step. Every React, Svelte, Vue.js, jQuery, Flutter, Android and iOS project has an upload token from the start; it is on the project's **Connection** page (Source Map Upload or Symbol Upload card), which can also regenerate it.
