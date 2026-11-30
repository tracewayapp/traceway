//go:build !telemetry_ch

package otelcontrollers

import "github.com/tracewayapp/traceway/backend/v2/app/db"

func countEmbeddedRows(table string) (int, error) {
	var count int
	err := db.TelemetryDB.QueryRow("SELECT COUNT(*) FROM " + table).Scan(&count)
	return count, err
}
