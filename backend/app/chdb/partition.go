//go:build telemetry_ch

package chdb

import (
	"errors"
	"fmt"
	"time"

	"github.com/ClickHouse/clickhouse-go/v2/lib/driver"
)

// MaxPartitionsPerInsert is ClickHouse's default max_partitions_per_insert_block.
const MaxPartitionsPerInsert = 100

// ErrTooManyPartitions is returned by Append when a row would take one insert
// past MaxPartitionsPerInsert partitions. Nothing has been sent, and the same
// rows will never fit, so it is not a transient error.
var ErrTooManyPartitions = fmt.Errorf("chdb: one insert would write rows into more than %d partitions", MaxPartitionsPerInsert)

// Partition is how a table is partitioned: by the day or the month of the time
// in one of its columns.
//
// ClickHouse refuses a synchronous insert that writes into more than
// max_partitions_per_insert_block partitions. An async insert is checked as part
// of its whole flush, which mixes many requests' rows, so BatchCtx turns that
// check off and SendBatch applies the same limit to each insert instead. Every
// insert whose times come from a client must go through SendBatch with its
// table's Partition: those times are not bounded, and one request could
// otherwise write a part into thousands of partitions.
type Partition struct {
	Column  string
	Monthly bool
}

// Daily is a table partitioned by toYYYYMMDD (or toDate) of column.
func Daily(column string) Partition { return Partition{Column: column} }

// Monthly is a table partitioned by toYYYYMM of column.
func Monthly(column string) Partition { return Partition{Column: column, Monthly: true} }

func (p Partition) key(t time.Time) int64 {
	y, m, d := t.UTC().Date()
	if p.Monthly {
		d = 0
	}
	return int64(y)*10000 + int64(m)*100 + int64(d)
}

// guard wraps a prepared batch so that Append refuses the row that would take it
// past MaxPartitionsPerInsert partitions.
func (p Partition) guard(batch driver.Batch) (driver.Batch, error) {
	for i, c := range batch.Columns() {
		if c.Name() == p.Column {
			return &partitionGuard{Batch: batch, partition: p, column: i, seen: make(map[int64]struct{})}, nil
		}
	}
	return nil, fmt.Errorf("chdb: partition column %q is not in the insert", p.Column)
}

type partitionGuard struct {
	driver.Batch
	partition Partition
	column    int
	seen      map[int64]struct{}
}

func (g *partitionGuard) Append(v ...any) error {
	if g.column >= len(v) {
		return fmt.Errorf("chdb: row has %d values, partition column %q is column %d", len(v), g.partition.Column, g.column)
	}
	t, ok := v[g.column].(time.Time)
	if !ok {
		return fmt.Errorf("chdb: partition column %q holds %T, not time.Time", g.partition.Column, v[g.column])
	}
	key := g.partition.key(t)
	if _, ok := g.seen[key]; !ok {
		if len(g.seen) == MaxPartitionsPerInsert {
			return ErrTooManyPartitions
		}
		g.seen[key] = struct{}{}
	}
	return g.Batch.Append(v...)
}

// AppendStruct cannot be checked against the partition limit.
func (g *partitionGuard) AppendStruct(any) error {
	return errors.New("chdb: AppendStruct is not supported by SendBatch")
}
