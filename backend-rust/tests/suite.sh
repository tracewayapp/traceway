# The black-box suites of the default build. check.sh and the workflow source it.
python3 tests/contract.py
python3 tests/load.py --clients 16 --batch 256 --requests 64 --audit --require-all
python3 tests/traces.py
python3 tests/parity_ops_moveover.py
python3 tests/native.py
python3 tests/symbols.py
python3 tests/mobile.py
python3 tests/dwarf.py
python3 tests/monitors.py
python3 tests/probes.py
python3 tests/monitor_host.py
python3 tests/egress.py
python3 tests/runner.py
if [[ -n ${SYNTHETICS_PLAYWRIGHT_DIR:-} ]]; then
    python3 tests/browser.py Browser.test_embedded
    for runner in "$reference" "$release"; do
        RUNNER="$runner/traceway-runner" python3 tests/browser.py Browser.test_remote
    done
fi
RUNNER="$release/traceway-runner" python3 tests/browser.py Stop
CLI="$release/traceway" python3 tests/channels.py
python3 tests/queries.py Queries.test_promql Queries.test_promql_operators Queries.test_promql_infos Queries.test_logql Queries.test_logql_pipelines Queries.test_loki_drilldown Queries.test_format_query Queries.test_unwrap_conversions Queries.test_envelopes Queries.test_extreme_queries
python3 tests/issues.py
python3 tests/archive.py
python3 tests/tokens.py
python3 tests/races.py
python3 tests/device.py
python3 tests/settings.py
python3 tests/agent_connections.py
python3 tests/members.py
python3 tests/documents.py
python3 tests/details.py
python3 tests/lists.py
python3 tests/sessions.py
python3 tests/sdk.py
python3 tests/progress.py
python3 tests/expressions.py
python3 tests/client_metrics.py
python3 tests/client_logs.py
python3 tests/parity_ingest.py
python3 tests/setup_flow.py
CLI="$release/traceway" WRITE_CLI="$release/traceway-write" python3 tests/mcp.py
GO_WRITE="$reference/traceway-write" WRITE_CLI="$release/traceway-write" python3 tests/mcp_writes.py
GO_CLI="$reference/traceway" CLI="$release/traceway" python3 tests/mcp_reads.py
GO_CLI="$reference/traceway" CLI="$release/traceway" python3 tests/cli_tables.py
GO_CLI="$reference/traceway" GO_WRITE="$reference/traceway-write" CLI="$release/traceway" WRITE_CLI="$release/traceway-write" python3 tests/cli_errors.py
GO_WRITE="$reference/traceway-write" WRITE_CLI="$release/traceway-write" python3 tests/cli_write_text.py
python3 tests/paging.py
python3 tests/slo.py
python3 tests/parity_dash.py
python3 tests/overview.py
python3 tests/explore.py
python3 tests/filters.py
python3 tests/profiles.py
python3 tests/shutdown.py
python3 tests/frontend.py
python3 tests/origin.py
python3 tests/self_monitor.py
python3 tests/request_limits.py
python3 tests/robustness.py
python3 tests/http1.py
python3 tests/rate_limits.py
python3 tests/gates.py
python3 tests/middleware.py
python3 tests/service_auth.py
python3 tests/proxies.py
python3 tests/self_export.py
python3 tests/self_monitoring.py
for runner in "$reference" "$release"; do
    if [[ -x $runner/traceway-runner ]]; then
        RUNNER="$runner/traceway-runner" python3 tests/self_monitoring.py Runner
    fi
done
python3 tests/parity_ops_monitoring.py
python3 tests/rollups.py
python3 tests/objects.py
python3 tests/upload_queue.py
python3 tests/visitor.py
python3 tests/sso.py
python3 tests/import_preview.py
python3 tests/sms.py
python3 tests/alerts.py
python3 tests/parity_notify.py
python3 tests/series.py
python3 tests/parity_ops_backfill.py
python3 tests/parity_ops.py
python3 tests/parity_follow.py
python3 tests/startup.py
python3 tests/ai.py
python3 tests/accounts.py
python3 tests/cancellation.py
python3 tests/transactions.py
python3 tests/status_pages.py
python3 tests/charts.py
python3 tests/distributions.py
python3 tests/prom_histogram.py
python3 tests/parity_metrics.py
python3 tests/prom_metadata.py
python3 tests/parity_promql.py
python3 tests/traceql.py
python3 tests/parity_loki.py
python3 tests/checks_accounts.py
python3 tests/checks_sdk_setup.py
python3 tests/checks_telemetry.py
python3 tests/checks_dashboards.py
python3 tests/checks_monitors.py
python3 tests/checks_oncall.py
python3 tests/checks_alerting.py
python3 tests/checks_query_apis.py
CLI="$release/traceway" WRITE_CLI="$release/traceway-write" python3 tests/security_regressions.py
for client in "$reference" "$release"; do
    echo "Testing both CLI editions in $client"
    CLI="$client/traceway" WRITE_CLI="$client/traceway-write" python3 tests/cli_positive.py
done
