#!/usr/bin/env bash
# Build the SQL-instrumented servers separately from the release binaries.
set -euo pipefail
cd "$(dirname "$0")"
work=$(mktemp -d)
work=$(cd "$work" && pwd)
trap 'rm -rf -- "$work"' EXIT
(cd ../cli && go build -o "$work/traceway" ./cmd/traceway &&
    go build -tags write -o "$work/traceway-write" ./cmd/traceway)
(cd ../backend && go build -o "$work/traceway-runner" ./cmd/traceway-runner)
cargo build --release --workspace --locked
python3 tests/audit.py go "$work"
python3 tests/audit.py loki "$work/loki"
python3 tests/audit.py rust "$work"
for language in go rust; do
    bash tests/audit_suite.sh "$work" "$language"
done
python3 tests/ingest_wire.py "$work/go-server" "$work/rust-server"
python3 tests/prom_compare.py "$work/go-server" "$work/rust-server"
python3 tests/log_compare.py "$work/loki/go-server" "$work/rust-server"
python3 tests/checklist.py "$work"
python3 tests/check_evidence.py "$work"
