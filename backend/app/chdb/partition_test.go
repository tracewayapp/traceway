//go:build telemetry_ch

package chdb

import (
	"context"
	"errors"
	"strings"
	"testing"
	"time"

	"github.com/ClickHouse/clickhouse-go/v2/lib/driver"
)

func TestPartitionGuardLimitsDistinctPartitions(t *testing.T) {
	first := time.Date(2026, 1, 1, 12, 0, 0, 0, time.UTC)
	for _, tc := range []struct {
		name      string
		partition Partition
		step      func(time.Time, int) time.Time
	}{
		{name: "daily", partition: Daily("recorded_at"), step: func(t time.Time, i int) time.Time { return t.AddDate(0, 0, i) }},
		{name: "monthly", partition: Monthly("recorded_at"), step: func(t time.Time, i int) time.Time { return t.AddDate(0, i, 0) }},
	} {
		t.Run(tc.name, func(t *testing.T) {
			b, err := tc.partition.guard(&fakeBatch{})
			if err != nil {
				t.Fatal(err)
			}
			for i := range MaxPartitionsPerInsert {
				if err := b.Append(tc.step(first, i)); err != nil {
					t.Fatalf("partition %d: %v", i+1, err)
				}
				// More rows in a partition already seen never count again.
				if err := b.Append(tc.step(first, i).Add(time.Hour)); err != nil {
					t.Fatalf("second row in partition %d: %v", i+1, err)
				}
			}
			if err := b.Append(tc.step(first, MaxPartitionsPerInsert)); !errors.Is(err, ErrTooManyPartitions) {
				t.Fatalf("partition %d: got %v, want ErrTooManyPartitions", MaxPartitionsPerInsert+1, err)
			}
		})
	}
}

// A day is a UTC day, whatever zone the time was given in: the tables keep UTC.
func TestPartitionGuardKeysByUTCDay(t *testing.T) {
	east := time.FixedZone("east", 10*60*60)
	if Daily("x").key(time.Date(2026, 3, 2, 5, 0, 0, 0, east)) != Daily("x").key(time.Date(2026, 3, 1, 19, 0, 0, 0, time.UTC)) {
		t.Fatal("the same instant must key to the same day")
	}
	if Monthly("x").key(time.Date(2026, 3, 1, 5, 0, 0, 0, east)) != Monthly("x").key(time.Date(2026, 2, 28, 0, 0, 0, 0, time.UTC)) {
		t.Fatal("05:00 on 1 March at +10 is still February in UTC")
	}
}

func TestPartitionGuardRejectsMisdeclaredColumn(t *testing.T) {
	if _, err := Daily("started_at").guard(&fakeBatch{}); err == nil || !strings.Contains(err.Error(), "started_at") {
		t.Fatalf("a column the insert does not have: got %v", err)
	}
	b, err := Daily("recorded_at").guard(&fakeBatch{})
	if err != nil {
		t.Fatal(err)
	}
	if err := b.Append(int64(1)); err == nil || !strings.Contains(err.Error(), "int64") {
		t.Fatalf("a partition value that is not a time: got %v", err)
	}
	if err := b.AppendStruct(struct{}{}); err == nil {
		t.Fatal("AppendStruct bypasses the guard and must be refused")
	}
}

// ErrTooManyPartitions must not read as a dropped connection, or SendBatch's
// callers would answer 503 and the client would retry rows that can never fit.
func TestErrTooManyPartitionsIsNotAConnError(t *testing.T) {
	if IsConnError(ErrTooManyPartitions) {
		t.Fatal("ErrTooManyPartitions classified as a connection error")
	}
}

func TestSendBatchAbortsInsertOverPartitionLimit(t *testing.T) {
	orig := Conn
	defer func() { Conn = orig }()
	fc := &fakeConn{prepareErrs: []error{nil}}
	Conn = fc

	first := time.Now().UTC()
	err := SendBatch(context.Background(), "INSERT INTO x", Daily("recorded_at"), func(b driver.Batch) error {
		for i := range MaxPartitionsPerInsert + 1 {
			if err := b.Append(first.AddDate(0, 0, -i)); err != nil {
				return err
			}
		}
		return nil
	})
	if !errors.Is(err, ErrTooManyPartitions) {
		t.Fatalf("got %v, want ErrTooManyPartitions", err)
	}
	if !fc.lastBatch.aborted || fc.lastBatch.sent {
		t.Fatalf("over the limit the batch must be aborted, not sent (aborted=%v sent=%v)", fc.lastBatch.aborted, fc.lastBatch.sent)
	}
}

func TestSendBatchRefusesUnknownPartitionColumn(t *testing.T) {
	orig := Conn
	defer func() { Conn = orig }()
	fc := &fakeConn{prepareErrs: []error{nil}}
	Conn = fc

	filled := false
	err := SendBatch(context.Background(), "INSERT INTO x", Daily("nope"), func(driver.Batch) error { filled = true; return nil })
	if err == nil || filled || !fc.lastBatch.aborted {
		t.Fatalf("got err=%v filled=%v aborted=%v, want an error before fill and an aborted batch", err, filled, fc.lastBatch.aborted)
	}
}
