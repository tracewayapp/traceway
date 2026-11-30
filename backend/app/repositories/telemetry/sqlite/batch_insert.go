//go:build !telemetry_ch && !telemetry_duckdb

package sqlite

import (
	"context"
	"slices"
	"strings"

	"github.com/tracewayapp/traceway/backend/v2/app/db"
)

// The SQLite driver scans the argument list for each placeholder. Modest
// multi-row statements amortize SQL parsing without making binding expensive.
const maxInsertParameters = 256

func insertRows[T any](ctx context.Context, rows []T, table, columns string, appendArgs func([]any, *T) []any) error {
	if len(rows) == 0 {
		return nil
	}
	tx, err := db.TelemetryDB.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()

	width := 1 + strings.Count(columns, ",")
	placeholders := "(" + strings.Repeat("?,", width-1) + "?)"
	batchSize := min(len(rows), maxInsertParameters/width)
	args := make([]any, 0, width*batchSize)
	statement := func(n int) string {
		return "INSERT INTO " + table + " (" + columns + ") VALUES " + strings.TrimSuffix(strings.Repeat(placeholders+",", n), ",")
	}
	fullQuery := statement(batchSize)
	for batch := range slices.Chunk(rows, batchSize) {
		args = args[:0]
		for i := range batch {
			args = appendArgs(args, &batch[i])
		}
		// A span that cannot be encoded contributes no arguments.
		if len(args) == 0 {
			continue
		}
		query := fullQuery
		if n := len(args) / width; n < batchSize {
			query = statement(n)
		}
		if _, err := tx.ExecContext(ctx, query, args...); err != nil {
			return err
		}
	}
	return tx.Commit()
}
