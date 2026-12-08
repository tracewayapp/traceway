//go:build telemetry_ch

package clickhouse

import "github.com/tracewayapp/traceway/backend/v2/app/chdb"

// How the tables that telemetry inserts write are partitioned, as the ClickHouse
// migrations define it. chdb.SendBatch holds every insert to
// chdb.MaxPartitionsPerInsert of them; these inserts carry times a client sent,
// which nothing else bounds. TestInsertPartitionsMatchSchema checks each one
// against the table. The inserts that still prepare their own batch write times
// the server chose (check_results, fired_notifications, slo_buckets) or an
// unpartitioned table (profiling_stacks).
var (
	aiTracesPartition          = chdb.Daily("recorded_at")
	endpointsPartition         = chdb.Daily("recorded_at")
	exceptionsPartition        = chdb.Daily("recorded_at")
	logRecordsPartition        = chdb.Daily("timestamp") // timestamp_date is toDate(timestamp)
	metricExemplarsPartition   = chdb.Monthly("recorded_at")
	metricHistogramsPartition  = chdb.Daily("recorded_at")
	metricPointsPartition      = chdb.Daily("recorded_at")
	profilesPartition          = chdb.Daily("recorded_at")
	profilingSamplesPartition  = chdb.Daily("start_time")
	sessionRecordingsPartition = chdb.Daily("recorded_at")
	sessionsPartition          = chdb.Daily("started_at")
	spansPartition             = chdb.Daily("recorded_at")
	tasksPartition             = chdb.Daily("recorded_at")
)
