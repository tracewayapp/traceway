#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
: "${SERVER:?provide an executable compiled for PostgreSQL and ClickHouse}"
export SERVER="$(realpath "$SERVER")"
case_test() {
    python3 tests/storage.py case "$1"
}
case_test contract.Persistence
case_test cancellation.Cancellation
case_test transactions.Transactions
case_test service_auth.Credentials.test_isolation
case_test service_auth.Credentials.test_disabled
case_test rate_limits.Limits.test_windows
case_test rate_limits.Limits.test_shared_oauth
case_test shards.Leases
case_test crash.Crash
case_test parity_ops_moveover
case_test parity_follow.ParityFollow.test_clickhouse_outage_answers_503
if [[ -n ${PEER:-} ]]; then
    SHARD_PEER="$(realpath "$PEER")" case_test shards.Leases
    SHARD_PEER="$(realpath "$PEER")" case_test crash.Crash
    GO_SERVER="$(realpath "$PEER")" case_test upgrade.Upgrade
    SERVER="$(realpath "$PEER")" case_test parity_follow.ParityFollow.test_clickhouse_outage_answers_503
    RESTART="$(realpath "$PEER")" case_test contract.Persistence
    RESTART="$(realpath "$PEER")" case_test series.Grouped.test_restart
    rust_server="$SERVER"
    SERVER="$(realpath "$PEER")" SHARD_PEER="$rust_server" case_test crash.Crash
    SERVER="$(realpath "$PEER")" RESTART="$rust_server" case_test contract.Persistence
    SERVER="$(realpath "$PEER")" RESTART="$rust_server" case_test series.Grouped.test_restart
fi
for test in client_logs.Quotas.test_log_budget gates.Gates.test_{clients,ingest,opamp,prefetch} runner.Runner.test_{delete_down,snoozed_recovery} rollups.Rollups frontend.Frontend.test_{domain,assets,origin} shutdown.Shutdown.test_ports upload_queue.Uploads.test_{pressure,symbols} client_metrics.ClientMetrics.test_{client,events} loki_fields.Fields log_templates.Templates.test_{templates,limits,parsers,boundaries} pipelines.Pipelines.test_{aggregate,stages} progress.Progress.test_{receive,reasons} expressions.Expressions.test_{functions,ranking} startup.Startup.test_bootstrap alerts.Alerts.test_{ai,poll,slo_recovery} series.Grouped.test_{edit,restart} import_preview.ImportPreview.test_{grafana,preview} sms.Sms.test_disabled sso.Sso.test_{setup,recover} visitor.Visitor profiles.Profiles overview.Overview ai.Calls accounts.Accounts.test_{project,membership,password} status_pages.Status charts.Charts slo.Objectives parity_follow.ParityFollow.test_{slo_stores_empty_metric_slices,whole_range_distribution_keeps_a_single_bucket_time} mcp.Mcp.test_http setup_flow.Setup.test_{decision,batch} paging.Paging.test_{channel,team,contacts,pages,schedule} prom_histogram.Histograms prom_metadata.Metadata distributions.Distributions.test_histograms sdk.Sdk.test_{rules,wire} details.Details.test_{ownership,attribute_limit,runs,sessions,browser} documents.Documents.test_{revision,widgets,templates,embed} contract.Contract.test_{otlp,log_query,metrics,filters} traces.Traces.test_{outline,graph,promotions,raw,search} \
            issues.Issues.test_grouping native.Native.test_ingest symbols.Symbols.test_{debug_id_and_rotation,replay} \
            monitors.Monitors.test_{list_order,incident,issue_notifications} queries.Queries.test_{promql,promql_operators} tokens.Tokens.test_write_scope device.Device.test_{approval,pkce} \
            mobile.Mobile.test_{android,otel,grouping} dwarf.Dwarf.test_{ios,fat,dart,flutter} channels.Channels.test_{validation,delivery,ack_link} probes.Probes.test_{https,tcp,restricted} runner.Runner.test_{disabled,remote} queries.Queries.test_{logql,logql_pipelines} \
            search_literals.Literals.test_{history,pages,logs} ch_monitor.Reporter.test_disks self_monitoring.Stores; do
    case_test "$test"
done
python3 tests/storage.py load --clients 16 --batch 256 --requests 64 --audit --require-all
if [[ -n ${PEER:-} ]]; then
    python3 tests/prom_compare.py --pgch "$PEER" "$SERVER"
fi
