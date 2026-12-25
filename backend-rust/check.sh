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
export SERVER="$release/traceway-rust"
source tests/suite.sh
TEST_COMMIT_RECOVERY=1 python3 tests/transactions.py
python3 tests/ingest_wire.py
for cli in traceway traceway-write; do
    CLI="$release/$cli" python3 tests/cli_logql.py
done
python3 tests/queries.py Queries.test_logql Queries.test_logql_pipelines
python3 tests/pipelines.py
python3 tests/log_templates.py
python3 tests/loki_fields.py
GO_SERVER="$reference/server" python3 tests/upgrade.py
SERVER="$reference/server" RESTART="$release/traceway-rust" python3 tests/contract.py Persistence
SERVER="$reference/server" RESTART="$release/traceway-rust" python3 tests/shutdown.py Shutdown.test_recording_is_readable_after_immediate_stop
SERVER="$reference/server" RESTART="$release/traceway-rust" python3 tests/series.py Grouped.test_restart
RESTART="$reference/server" python3 tests/contract.py Persistence
RESTART="$reference/server" python3 tests/shutdown.py Shutdown.test_recording_is_readable_after_immediate_stop
RESTART="$reference/server" python3 tests/series.py Grouped.test_restart
python3 tests/cli_surface.py "$reference" "$release"
python3 tests/mcp_inputs.py "$reference" "$release"
python3 tests/mcp_texts.py "$reference" "$release"
python3 tests/prom_compare.py "$reference/server" "$release/traceway-rust"
CLI="$release/traceway" python3 tests/go_contract.py
