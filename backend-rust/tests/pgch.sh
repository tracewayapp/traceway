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
for test in $(sed -n 's/^ *def \(test_[a-z_]*\).*/\1/p' tests/settings.py); do
    case_test "settings.Settings.$test"
done
for test in $(sed -n 's/^ *def \(test_[a-z_]*\).*/\1/p' tests/replicas.py); do
    case_test "replicas.Replicas.$test"
done
case_test crash.Crash
for test in $(sed -n 's/^ *def \(test_[a-z_]*\).*/\1/p' tests/handover.py); do
    case_test "handover.Handover.$test"
done
for test in $(sed -n 's/^ *def \(test_[a-z_]*\).*/\1/p' tests/explore.py); do
    case_test "explore.Explore.$test"
done
for test in $(sed -n 's/^class \([A-Z][A-Za-z]*\)(Filtered).*/\1/p; s/^ *def \(test_[a-z_]*\).*/.\1/p' tests/filters.py); do
    case $test in
        .*) case_test "filters.$class$test" ;;
        *) class=$test ;;
    esac
done
case_test parity_ops_moveover
case_test parity_follow.ParityFollow.test_clickhouse_outage_answers_503
for test in outage.Outage.test_{a_moment_without_clickhouse_loses_no_insert,a_slow_insert_holds_up_nobody,sessions_come_back,a_deleted_rule_and_a_new_error,a_session_that_dies_under_a_statement,a_repeated_statement_is_prepared,a_refused_connection_does_not_keep_others_out,a_page_that_reads_clickhouse_twice,an_upload_without_a_thread_to_spare,a_slow_service_holds_up_no_write,uploads_outlive_a_stuck_database,pages_answer_while_clickhouse_does_not,an_exception_after_the_status_is_no_success,an_outage_is_reported_in_a_few_words}; do
    case_test "$test"
done
if [[ -n ${PEER:-} ]]; then
    for test in two_first_starts an_error_two_servers_receive_alerts_once two_servers_report_an_impact_once two_servers_report_an_objective_once an_edit_starts_the_cooldown_over a_monitor_is_deleted_while_it_is_scheduled; do
        PEER="$(realpath "$PEER")" case_test "replicas.Replicas.test_$test"
    done
    for test in finish_elsewhere setup_and_invitations finish_after_a_switch an_address_the_provider_does_not_confirm; do
        PEER="$(realpath "$PEER")" case_test "sso.Mixed.test_$test"
    done
    SHARD_PEER="$(realpath "$PEER")" case_test shards.Leases
    SHARD_PEER="$(realpath "$PEER")" case_test crash.Crash
    GO_SERVER="$(realpath "$PEER")" case_test upgrade.Upgrade
    RESTART="$(realpath "$PEER")" case_test shutdown.Shutdown.test_recording_is_readable_after_immediate_stop
    SERVER="$(realpath "$PEER")" case_test parity_follow.ParityFollow.test_clickhouse_outage_answers_503
    RESTART="$(realpath "$PEER")" case_test contract.Persistence
    RESTART="$(realpath "$PEER")" case_test series.Grouped.test_restart
    rust_server="$SERVER"
    SERVER="$(realpath "$PEER")" RESTART="$rust_server" case_test shutdown.Shutdown.test_recording_is_readable_after_immediate_stop
    SERVER="$(realpath "$PEER")" SHARD_PEER="$rust_server" case_test crash.Crash
    SERVER="$(realpath "$PEER")" RESTART="$rust_server" case_test contract.Persistence
    SERVER="$(realpath "$PEER")" RESTART="$rust_server" case_test series.Grouped.test_restart
fi
for test in client_logs.Quotas.test_{log_budget,native_messages} parity_ingest.Ingest.test_{histogram_as_protojson_writes_it,a_far_time_costs_no_other_record,a_span_without_a_time_in_a_long_export} gates.Gates.test_{clients,ingest,opamp,prefetch} runner.Runner.test_{delete_down,snoozed_recovery} rollups.Rollups.test_{windows,what_go_left_on_clickhouse} races.Races.test_{one_of_a_name,every_edit_counts,one_organization,uploads,a_locked_row_delays_only_who_needs_it} frontend.Frontend.test_{domain,assets,origin} shutdown.Shutdown.test_ports upload_queue.Uploads.test_{pressure,symbols} client_metrics.ClientMetrics.test_{client,events} loki_fields.Fields log_templates.Templates.test_{templates,limits,parsers,boundaries} pipelines.Pipelines.test_{aggregate,stages} progress.Progress.test_{receive,reasons,step_labels} expressions.Expressions.test_{functions,ranking,refusals} startup.Startup.test_bootstrap alerts.Alerts.test_{ai,poll,slo_recovery,a_new_error_that_many_send_at_once} series.Grouped.test_{edit,restart} import_preview.ImportPreview.test_{grafana,preview,a_panel_that_cannot_be_read_costs_a_warning} sms.Sms.test_disabled sso.Sso.test_{setup,recover} sso.Keys visitor.Visitor profiles.Profiles.test_{formats,wire_errors,ingest,gauges,archive,many_samples_of_few_stacks,types_without_a_sample_in_the_range} overview.Overview.test_{metrics,organization_fields} overview.Organization.test_{servers,servers_are_remembered,issues} sessions.Sessions.test_{end_stays,duration_order,refused_report,a_retried_request_stores_its_errors_once} ai.Calls.test_{grouping,a_cost_that_is_no_number} accounts.Accounts.test_{project,membership,password} status_pages.Status.test_{history,visitors_share_a_page} charts.Charts slo.Objectives.test_{slos,preview_by_hour,keys} parity_follow.ParityFollow.test_{slo_stores_empty_metric_slices,whole_range_distribution_has_one_value} mcp.Mcp.test_http setup_flow.Setup.test_{decision,batch} paging.Paging.test_{channel,team,contacts,pages,schedule} prom_histogram.{Histograms,Notes} prom_metadata.Metadata distributions.Distributions.test_histograms sdk.Sdk.test_{rules,wire} details.Details.test_{ownership,owner_of_a_retried_span,trace_past_the_read_limit,attribute_limit,runs,sessions,browser} lists.Lists.test_{groups,chart,runs,ai,payload_failure,partitions,pages_of_equal_rows} documents.Documents.test_{revision,widgets,templates,names,embed,search} contract.Contract.test_{otlp,field_names,log_query,metrics,filters} traces.Traces.test_{outline,graph,promotions,raw,search} \
            issues.Issues.test_{grouping,a_page_reads_all_trends_at_once} native.Native.test_{ingest,refusals,nulls_and_far_dates,null_scalars,a_small_upload_takes_little_memory} symbols.Symbols.test_{debug_id_and_rotation,replay,stale_index,large_upload} \
            monitors.Monitors.test_{list_order,incident,issue_notifications} queries.Queries.test_{promql,promql_operators} tokens.Tokens.test_write_scope device.Device.test_{approval,pkce} \
            mobile.Mobile.test_{android,otel,grouping} dwarf.Dwarf.test_{ios,fat,dart,flutter} channels.Channels.test_{validation,delivery,ack_link,webhook_host} probes.Probes.test_{https,tcp,restricted} runner.Runner.test_{disabled,remote} queries.Queries.test_{logql,logql_pipelines} \
            search_literals.Literals.test_{history,pages,logs} ch_monitor.Reporter.test_disks self_monitoring.Stores self_monitoring.ChildSpans self_monitoring.StoreErrors \
            shutdown.Shutdown.test_closed_while_migrating \
            upload_queue.Uploads.test_store_errors symbols.Symbols.test_shared_index symbols.Symbols.test_functions symbols.Symbols.test_file_mode mobile.Mobile.test_retrace dwarf.Dwarf.test_cpp dwarf.Dwarf.test_flutter_paths; do
    case_test "$test"
done
# Query paths: TraceQL, PromQL, LogQL and the lists read from ClickHouse.
for test in traceql.Engine.test_{filters,long_predicate,metrics,missing_buckets_and_boundaries} \
            traceql.Grafana.test_{mixed_targets,mode_and_missing_datasource,round_trip,tempo_panels,variable_bounds,wrapped_and_invalid_roots} \
            traceql.SharedDashboard.test_shared_dashboard_scope_and_labels traceql.Validation.test_{slo_refuses_traceql,widgets} \
            traceql.Storage.test_{conditions_and_retries,duplicate_attribute_and_large_average,native_identity_and_debug_ids,retry_window,scope} \
            traceql.WidgetSource.test_{instant_and_interval_alignment,query_errors,typed_labels_and_scopes,widget_source} parity_promql.MetadataCut parity_promql.Parity parity_loki.Loki \
            traces.Traces.test_order queries.Queries.test_{loki_drilldown,promql_infos} log_templates.Templates.test_characters \
            contract.Contract.test_query_errors details.Details.test_lists_and_series \
            parity_dash.Dashboards.test_{copy,embed_ignores_saved_filters_of_query_sources,grafana_mixed_sources_and_variables,logql_sources,populate_defaults_without_template,widget_update_keeps_config} \
            parity_dash.Objectives.test_{counters_must_stay_distinct,query_problems,validation,worker_scores_query_slices} \
            parity_metrics.{Hourly,Objectives} parity_notify.Notify.test_impact_reads_the_slowest_request parity_metrics.Population.test_{caps_survive_a_restart,country_and_page} \
            parity_metrics.Rules.test_{distribution_thresholds,a_release_regression_is_reported_once}; do
    case_test "$test"
done
# An application extending traceway_rust in-process (one single binary).
if [[ -n ${EXTENSION_BIN:-} ]]; then
    app="$(realpath "$EXTENSION_BIN")"
    for test in $(sed -n 's/^ *def \(test_[a-z_]*\).*/\1/p' tests/extensions.py); do
        SERVER="$app" case_test "extensions.Extensions.$test"
    done
fi
python3 tests/storage.py load --clients 16 --batch 256 --requests 64 --audit --require-all
if [[ -n ${PEER:-} ]]; then
    python3 tests/prom_compare.py --pgch "$PEER" "$SERVER"
fi
