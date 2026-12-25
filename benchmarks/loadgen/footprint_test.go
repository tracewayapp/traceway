package main

import (
	"compress/gzip"
	"context"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	coltracepb "go.opentelemetry.io/proto/otlp/collector/trace/v1"
	"google.golang.org/protobuf/proto"
)

func readSpans(t *testing.T, r *http.Request) []uint64 {
	t.Helper()
	gz, err := gzip.NewReader(r.Body)
	if err != nil {
		t.Errorf("gunzip: %v", err)
		return nil
	}
	body, err := io.ReadAll(gz)
	if err != nil {
		t.Errorf("read: %v", err)
		return nil
	}
	var req coltracepb.ExportTraceServiceRequest
	if err := proto.Unmarshal(body, &req); err != nil {
		t.Errorf("unmarshal: %v", err)
		return nil
	}
	var starts []uint64
	for _, rs := range req.ResourceSpans {
		for _, ss := range rs.ScopeSpans {
			for _, s := range ss.Spans {
				starts = append(starts, s.StartTimeUnixNano)
			}
		}
	}
	return starts
}

func TestSendRowsStoresTheExactCountPast503s(t *testing.T) {
	var mu sync.Mutex
	var stored []uint64
	requests := 0
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		defer mu.Unlock()
		requests++
		if requests%3 == 1 {
			w.Header().Set("Retry-After", "1")
			w.WriteHeader(http.StatusServiceUnavailable)
			return
		}
		stored = append(stored, readSpans(t, r)...)
	}))
	defer srv.Close()

	at := time.Now().UTC().Add(-72 * time.Hour)
	rows := 2*footprintBatchRows + 17
	if err := sendRows(t.Context(), srv.Client(), config{target: srv.URL}, footprintLoad{sender: spansSender{}, clients: 4, resend: true}, rows, at); err != nil {
		t.Fatal(err)
	}
	if len(stored) != rows {
		t.Errorf("stored %d rows, want %d", len(stored), rows)
	}
	for _, start := range stored {
		if age := at.Sub(time.Unix(0, int64(start))); age < 0 || age > time.Minute {
			t.Fatalf("a row starts %s before the requested time", age)
		}
	}
}

func TestSendRowsFailsWhenRowsAreLost(t *testing.T) {
	rejected, err := proto.Marshal(&coltracepb.ExportTraceServiceResponse{
		PartialSuccess: &coltracepb.ExportTracePartialSuccess{RejectedSpans: 2},
	})
	if err != nil {
		t.Fatal(err)
	}
	cases := map[string]struct {
		answer http.HandlerFunc
		want   string
	}{
		"503 for a batch that may be half stored": {func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusServiceUnavailable) }, "503"},
		"server error":  {func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusInternalServerError) }, "status 500"},
		"rejected rows": {func(w http.ResponseWriter, _ *http.Request) { _, _ = w.Write(rejected) }, "2 rows rejected"},
	}
	for name, c := range cases {
		t.Run(name, func(t *testing.T) {
			srv := httptest.NewServer(c.answer)
			defer srv.Close()
			err := sendRows(t.Context(), srv.Client(), config{target: srv.URL}, footprintLoad{sender: spansSender{}, clients: 1}, 10, time.Now())
			if err == nil || !strings.Contains(err.Error(), c.want) {
				t.Errorf("got %v, want an error with %q", err, c.want)
			}
		})
	}
}

func TestInParallel(t *testing.T) {
	var mu sync.Mutex
	var done []int
	if err := inParallel(t.Context(), 3, 20, func(_ context.Context, i int) error {
		mu.Lock()
		defer mu.Unlock()
		done = append(done, i)
		return nil
	}); err != nil {
		t.Fatal(err)
	}
	slices.Sort(done)
	for i, got := range done {
		if got != i {
			t.Fatalf("ran %v, want each of 0..19 once", done)
		}
	}
	if len(done) != 20 {
		t.Fatalf("ran %d of 20", len(done))
	}

	boom := errors.New("boom")
	calls := 0
	err := inParallel(t.Context(), 1, 20, func(_ context.Context, i int) error {
		calls++
		if i == 4 {
			return boom
		}
		return nil
	})
	if !errors.Is(err, boom) || calls != 5 {
		t.Errorf("got %v after %d calls, want boom after 5", err, calls)
	}
}

func TestParseProcStatus(t *testing.T) {
	use, err := parseProcStatus([]byte("Name:\ttraceway\nVmHWM:\t  900 kB\nVmRSS:\t  700 kB\nRssAnon:\t  400 kB\nRssFile:\t  300 kB\nRssShmem:\t  0 kB\nThreads:\t9\n"))
	if err != nil {
		t.Fatal(err)
	}
	if want := (memoryUse{Anon: 400 << 10, File: 300 << 10, Total: 700 << 10}); use != want {
		t.Errorf("got %+v, want %+v", use, want)
	}
	// What the kernel shows for a process that has exited but was not waited for.
	if _, err := parseProcStatus([]byte("Name:\ttraceway\nState:\tZ (zombie)\nThreads:\t1\n")); err == nil {
		t.Error("a status without memory lines was read as zero memory")
	}
}

func TestCheckRows(t *testing.T) {
	all := storedRows{logs: 200_000, requests: 278_000}
	cases := map[string]struct {
		stored, left storedRows
		ok           bool
	}{
		"expired":              {all, storedRows{logs: 20_000, requests: 27_700}, true},
		"nothing expired":      {all, all, false},
		"requests not expired": {all, storedRows{logs: 20_000, requests: 278_000}, false},
		"logs stored twice":    {storedRows{logs: 204_096, requests: 278_000}, storedRows{logs: 20_000, requests: 27_700}, false},
		"no requests":          {storedRows{logs: 200_000}, storedRows{logs: 20_000}, false},
	}
	for name, c := range cases {
		if err := checkRows(c.stored, c.left); (err == nil) != c.ok {
			t.Errorf("%s: got %v", name, err)
		}
	}
}

func TestTelemetryDiskCountsOnlyTheTelemetryStore(t *testing.T) {
	dir := t.TempDir()
	for name, size := range map[string]int{
		"traceway.db":                       1000,
		"backend-1.log":                     1000,
		"storage/traceway_telemetry.db":     1000,
		"traceway_telemetry.db":             5,
		"traceway_telemetry.db-wal":         7,
		"traceway_telemetry.duckdb.tmp/one": 11,
	} {
		path := filepath.Join(dir, name)
		if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(path, make([]byte, size), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	if got := (&footprintRun{dir: dir}).telemetryDisk(); got != 23 {
		t.Errorf("got %d bytes, want 23", got)
	}
}

func TestCheckLimits(t *testing.T) {
	values := []measurement{
		{Key: "under", Label: "Under", Value: 100, Unit: "MB"},
		{Key: "over", Label: "Over", Value: 100.5, Unit: "MB"},
		{Key: "open", Label: "Open", Value: 5000, Unit: "MB"},
	}
	limits := map[string]footprintLimit{
		"under": {Measured: 70, Limit: 100},
		"over":  {Measured: 70, Limit: 100},
		"open":  {Note: "no limit yet"},
	}
	checked, failures := checkLimits(values, limits)
	if len(checked) != 3 || checked[0].Over || !checked[1].Over || checked[2].Over {
		t.Errorf("checked = %+v, want only the second over its limit", checked)
	}
	if len(failures) != 1 || !strings.Contains(failures[0], "Over is 100.5 MB, over its limit of 100.0 MB") {
		t.Errorf("failures = %q", failures)
	}

	renamed := []measurement{{Key: "new_name", Label: "Renamed", Value: 1, Unit: "MB"}}
	_, failures = checkLimits(renamed, map[string]footprintLimit{"old_name": {Limit: 100}})
	if len(failures) != 2 {
		t.Errorf("a renamed value gave %q, want one failure for each name", failures)
	}
}

func TestSummaryNamesWhatFailed(t *testing.T) {
	report := &footprintReport{Build: "sqlite", Stages: []footprintStage{{Name: "Ingest", PeakAnonMB: 120, PeakFileMB: 800, PeakTotalMB: 920, PeakDiskMB: 3000, Seconds: 30}}}
	report.Values, report.Failures = checkLimits(
		[]measurement{{Key: "a", Label: "Peak memory", Value: 120, Unit: "MB"}, {Key: "b", Label: "Default settings", Value: 900, Unit: "MB"}},
		map[string]footprintLimit{"a": {Measured: 60, Limit: 90}, "b": {Note: "no limit until #592"}},
	)
	summary := summaryMarkdown(report)
	for _, want := range []string{
		"| Peak memory | 120.0 MB | 60.0 | 90.0 | **over the limit** |",
		"| Default settings | 900.0 MB |  |  | no limit until #592 |",
		"| Ingest | 120.0 MB | 800.0 MB | 920.0 MB | 3000.0 MB | 30 s |",
		"- Peak memory is 120.0 MB, over its limit of 90.0 MB",
	} {
		if !strings.Contains(summary, want) {
			t.Errorf("summary lacks %q:\n%s", want, summary)
		}
	}
}

// The file is edited by hand, so a typo in it should fail here and not after a
// full run.
func TestCommittedLimits(t *testing.T) {
	for _, build := range []string{"sqlite", "duckdb"} {
		limits, err := loadLimits(filepath.Join("..", "footprint", "limits.json"), build)
		if err != nil {
			t.Fatal(err)
		}
		if len(limits) == 0 {
			t.Errorf("%s has no entries", build)
		}
		for key, l := range limits {
			switch {
			case l.Limit == 0 && l.Note == "":
				t.Errorf("%s: %s has neither a limit nor a note that says why", build, key)
			case l.Limit > 0 && (l.Measured <= 0 || l.Limit <= l.Measured):
				t.Errorf("%s: %s has a limit of %v for a baseline of %v", build, key, l.Limit, l.Measured)
			}
		}
	}
}

func TestLoadLimitsRefusesATypo(t *testing.T) {
	path := filepath.Join(t.TempDir(), "limits.json")
	if err := os.WriteFile(path, []byte(`{"sqlite": {"idle_memory_mb": {"measured": 1, "limits": 2}}}`), 0o644); err != nil {
		t.Fatal(err)
	}
	if _, err := loadLimits(path, "sqlite"); err == nil {
		t.Error("an unknown field was accepted, so its limit would not apply")
	}
	if _, err := loadLimits(path, "duckdb"); err == nil {
		t.Error("a build without limits was accepted")
	}
}
