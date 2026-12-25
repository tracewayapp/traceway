#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
: "${SERVER:?provide a server built for DuckDB}"
export TEST_TELEMETRY=duckdb
TEST_COMMIT_RECOVERY=1 python3 tests/transactions.py
for suite in service_auth rate_limits cancellation client_logs gates contract rollups frontend shutdown upload_queue client_metrics loki_fields log_templates pipelines expressions progress alerts series import_preview sms sso visitor profiles overview explore filters ai accounts status_pages charts slo setup_flow paging prom_histogram prom_metadata distributions sdk details lists sessions documents traces issues races archive symbols mobile dwarf monitors probes channels runner search_literals traceql self_monitoring; do
    python3 "tests/$suite.py"
done
python3 tests/queries.py
for parity in tests/parity_*.py; do
    python3 "$parity"
done
python3 tests/startup.py Startup.test_bootstrap Startup.test_cleanup Startup.test_reject
python3 tests/mcp.py Mcp.test_http
python3 tests/device.py Device.test_pkce
python3 tests/native.py Native.test_ingest Native.test_boundaries Native.test_null_scalars Native.test_a_small_upload_takes_little_memory
python3 tests/native.py --bench
if [[ -n ${PEER:-} ]]; then
    GO_SERVER="$PEER" python3 tests/upgrade.py
    RESTART="$PEER" python3 tests/contract.py Persistence
    RESTART="$PEER" python3 tests/shutdown.py Shutdown.test_recording_is_readable_after_immediate_stop
    RESTART="$PEER" python3 tests/series.py Grouped.test_restart
    rust_server="$SERVER"
    SERVER="$PEER" RESTART="$rust_server" python3 tests/contract.py Persistence
    SERVER="$PEER" RESTART="$rust_server" python3 tests/shutdown.py Shutdown.test_recording_is_readable_after_immediate_stop
    SERVER="$PEER" RESTART="$rust_server" python3 tests/series.py Grouped.test_restart
fi
python3 tests/load.py --clients 16 --batch 256 --requests 64 --audit --require-all
if [[ -n ${PEER:-} ]]; then
    python3 tests/prom_compare.py "$PEER" "$SERVER"
fi
