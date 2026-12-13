#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")"
reference=$(mktemp -d)
reference=$(cd "$reference" && pwd)
trap 'rm -rf -- "$reference"' EXIT
(cd ../backend && go build -ldflags="-s -w" -o "$reference/server" ./cmd/traceway)
(cd ../cli && go build -ldflags="-s -w" -o "$reference/traceway" ./cmd/traceway &&
  go build -tags write -ldflags="-s -w" -o "$reference/traceway-write" ./cmd/traceway)

cargo fmt --all -- --check
cargo clippy --workspace --all-targets --release --locked -- -D warnings
cargo test --workspace --release --locked
cargo build --workspace --release --locked
release=$(cargo metadata --no-deps --format-version 1 --locked | python3 -c 'import json, sys; print(json.load(sys.stdin)["target_directory"])')/release
if [[ -n ${SYNTHETICS_PLAYWRIGHT_DIR:-} ]]; then
    (cd ../backend && go build -o "$reference/traceway-runner" ./cmd/traceway-runner)
fi
unset RESTART
for backend in "$reference/server" "$release/traceway-rust"; do
    export SERVER="$backend"
    if [[ "$backend" == "$reference/server" ]]; then
        export TEST_ROUTE_FILE="$reference/go.requests"
    else
        export TEST_ROUTE_FILE="$reference/rust.requests"
    fi
    echo "Testing server $SERVER"
    python3 tests/contract.py
    python3 tests/load.py --clients 16 --batch 256 --requests 64 --audit --require-all
    python3 tests/traces.py
    python3 tests/native.py
    python3 tests/symbols.py
    python3 tests/mobile.py
    python3 tests/dwarf.py
    python3 tests/monitors.py
    python3 tests/probes.py
    python3 tests/runner.py
    if [[ -n ${SYNTHETICS_PLAYWRIGHT_DIR:-} ]]; then
        python3 tests/browser.py Browser.test_embedded
        for runner in "$reference" "$release"; do
            RUNNER="$runner/traceway-runner" python3 tests/browser.py Browser.test_remote
        done
    fi
    python3 tests/channels.py
    python3 tests/queries.py Queries.test_promql Queries.test_promql_operators
    python3 tests/issues.py
    python3 tests/archive.py
    python3 tests/tokens.py
    python3 tests/device.py
    python3 tests/members.py
    python3 tests/documents.py
    python3 tests/details.py
    python3 tests/sdk.py
    python3 tests/progress.py
    python3 tests/expressions.py
    python3 tests/client_metrics.py
    python3 tests/setup_flow.py
    python3 tests/mcp.py Mcp.test_http
    GO_WRITE="$reference/traceway-write" WRITE_CLI="$release/traceway-write" python3 tests/mcp_writes.py
    GO_CLI="$reference/traceway" CLI="$release/traceway" python3 tests/mcp_reads.py
    GO_CLI="$reference/traceway" CLI="$release/traceway" python3 tests/cli_tables.py
    python3 tests/paging.py
    python3 tests/slo.py
    python3 tests/overview.py
    python3 tests/profiles.py
    python3 tests/shutdown.py
    python3 tests/frontend.py
    python3 tests/self_monitor.py
    python3 tests/request_limits.py
    python3 tests/gates.py
    python3 tests/middleware.py
    python3 tests/proxies.py
    python3 tests/self_export.py
    python3 tests/rollups.py
    python3 tests/objects.py
    python3 tests/upload_queue.py
    python3 tests/visitor.py
    python3 tests/sso.py
    python3 tests/import_preview.py
    python3 tests/sms.py
    python3 tests/alerts.py
    python3 tests/series.py
    python3 tests/startup.py
    python3 tests/ai.py
    python3 tests/accounts.py
    python3 tests/status_pages.py
    python3 tests/charts.py
    python3 tests/distributions.py
    python3 tests/prom_histogram.py
    python3 tests/prom_metadata.py
    for client in "$reference" "$release"; do
        echo "Testing both CLI editions in $client"
        CLI="$client/traceway" WRITE_CLI="$client/traceway-write" python3 tests/cli_positive.py
    done
done
unset TEST_ROUTE_FILE
python3 tests/ingest_wire.py "$reference/server" "$release/traceway-rust"
LOKI=1 SERVER="$release/traceway-rust" python3 tests/middleware.py
for cli in traceway traceway-write; do
    CLI="$release/$cli" SERVER="$release/traceway-rust" python3 tests/cli_logql.py
done
SERVER="$release/traceway-rust" python3 tests/queries.py Queries.test_logql Queries.test_logql_pipelines
SERVER="$release/traceway-rust" python3 tests/pipelines.py
SERVER="$release/traceway-rust" python3 tests/log_templates.py
SERVER="$release/traceway-rust" python3 tests/loki_fields.py
SERVER="$reference/server" RESTART="$release/traceway-rust" python3 tests/contract.py Persistence
SERVER="$reference/server" RESTART="$release/traceway-rust" python3 tests/series.py Grouped.test_restart
SERVER="$release/traceway-rust" RESTART="$reference/server" python3 tests/contract.py Persistence
SERVER="$release/traceway-rust" RESTART="$reference/server" python3 tests/series.py Grouped.test_restart
python3 tests/cli_surface.py "$reference" "$release"
python3 tests/mcp_inputs.py "$reference" "$release"
python3 tests/prom_compare.py "$reference/server" "$release/traceway-rust"
CLI="$release/traceway" SERVER="$release/traceway-rust" python3 tests/go_contract.py
python3 tests/inventory.py "$reference" "$release" "$@"
