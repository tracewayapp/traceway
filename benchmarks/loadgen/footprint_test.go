package main

import (
	"compress/gzip"
	"context"
	"encoding/json"
	"errors"
	"io"
	"maps"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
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
		"503 for spans": {func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusServiceUnavailable) }, "could store part of it twice"},
		"server error":  {func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusInternalServerError) }, "status 500"},
		"rejected rows": {func(w http.ResponseWriter, _ *http.Request) { _, _ = w.Write(rejected) }, "2 rows rejected"},
	}
	for name, c := range cases {
		t.Run(name, func(t *testing.T) {
			var requests atomic.Int32
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				requests.Add(1)
				c.answer(w, r)
			}))
			defer srv.Close()
			spans := footprintLoads[0]
			if spans.sender.Name() != "spans" {
				t.Fatalf("the first load is %s", spans.sender.Name())
			}
			err := sendRows(t.Context(), srv.Client(), config{target: srv.URL}, spans, 10, time.Now())
			if err == nil || !strings.Contains(err.Error(), c.want) {
				t.Errorf("got %v, want an error with %q", err, c.want)
			}
			if n := requests.Load(); n != 1 {
				t.Errorf("the batch was sent %d times", n)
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
	stored := storedRows{logs: 200_000, spans: 278_000, requests: 278_000}
	left := storedRows{logs: 20_000, spans: 27_700, requests: 27_700}
	if err := checkRows(stored, left); err != nil {
		t.Errorf("a good run was refused: %v", err)
	}
	cases := map[string]struct {
		change func(stored, left *storedRows)
		want   string
	}{
		"logs missing":         {func(stored, _ *storedRows) { stored.logs = 195_904 }, "195904 log records stored"},
		"logs stored twice":    {func(stored, _ *storedRows) { stored.logs = 204_096 }, "204096 log records stored"},
		"no spans":             {func(stored, _ *storedRows) { stored.spans = 0 }, "no spans stored"},
		"no requests":          {func(stored, _ *storedRows) { stored.requests = 0 }, "no requests stored"},
		"logs not expired":     {func(_, left *storedRows) { left.logs = 200_000 }, "retention left 200000 of 200000 log records"},
		"spans not expired":    {func(_, left *storedRows) { left.spans = 278_000 }, "retention left 278000 of 278000 spans"},
		"requests not expired": {func(_, left *storedRows) { left.requests = 278_000 }, "retention left 278000 of 278000 requests"},
		"too much expired":     {func(_, left *storedRows) { left.spans = 0 }, "retention left 0 of 278000 spans"},
	}
	for name, c := range cases {
		stored, left := stored, left
		c.change(&stored, &left)
		if err := checkRows(stored, left); err == nil || !strings.Contains(err.Error(), c.want) {
			t.Errorf("%s: got %v, want %q", name, err, c.want)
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

// The file is edited by hand, so a mistake in it should fail here and not in a run
// that takes minutes, or never when a limit is far too high.
func TestCommittedLimits(t *testing.T) {
	for _, build := range []string{"sqlite", "duckdb"} {
		limits, err := loadLimits(filepath.Join("..", "footprint", "limits.json"), build)
		if err != nil {
			t.Fatal(err)
		}
		for key, l := range limits {
			switch {
			case l.Limit == 0 && l.Note == "":
				t.Errorf("%s: %s has neither a limit nor a note that says why", build, key)
			case l.Limit > 0 && (l.Limit <= l.Measured || l.Limit > 1.5*l.Measured+1):
				t.Errorf("%s: %s has a limit of %v, want 1.5 times its baseline of %v", build, key, l.Limit, l.Measured)
			}
		}
	}
}

func TestLoadLimitsRefusesMistakes(t *testing.T) {
	complete := map[string]footprintLimit{}
	for key := range footprintValues {
		complete[key] = footprintLimit{Measured: 2, Limit: 3}
	}
	write := func(t *testing.T, content any) string {
		raw, err := json.Marshal(content)
		if err != nil {
			t.Fatal(err)
		}
		path := filepath.Join(t.TempDir(), "limits.json")
		if err := os.WriteFile(path, raw, 0o644); err != nil {
			t.Fatal(err)
		}
		return path
	}
	if _, err := loadLimits(write(t, map[string]any{"sqlite": complete}), "sqlite"); err != nil {
		t.Errorf("a complete file was refused: %v", err)
	}

	misspelled := maps.Clone(complete)
	delete(misspelled, "idle_memory_mb")
	incomplete := maps.Clone(misspelled)
	negative := maps.Clone(complete)
	negative["idle_memory_mb"] = footprintLimit{Measured: 2, Limit: -3}
	misspelled["idel_memory_mb"] = footprintLimit{Measured: 2, Limit: 3}
	cases := map[string]struct {
		content any
		want    string
	}{
		"unknown field": {map[string]any{"sqlite": map[string]any{"idle_memory_mb": map[string]any{"measured": 1, "limits": 2}}}, "unknown field"},
		"other build":   {map[string]any{"duckdb": complete}, "no limits for the sqlite build"},
		"misspelled":    {map[string]any{"sqlite": misspelled}, "idel_memory_mb, which is not a value"},
		"missing":       {map[string]any{"sqlite": incomplete}, "no entry for idle_memory_mb"},
		"negative":      {map[string]any{"sqlite": negative}, "idle_memory_mb has a negative limit"},
	}
	for name, c := range cases {
		if _, err := loadLimits(write(t, c.content), "sqlite"); err == nil || !strings.Contains(err.Error(), c.want) {
			t.Errorf("%s: got %v, want %q", name, err, c.want)
		}
	}
}

// The backend deletes expired rows, files and cache entries on start: with the paths of
// a real instance, the run would delete that instance's data.
func TestOverridesCannotReachExistingData(t *testing.T) {
	for _, key := range []string{"SQLITE_PATH", "STORAGE_PATH", "STORAGE_TYPE", "DB_TYPE", "SQLITE_RETENTION_DAYS", "PORTS", "SOURCEMAP_CACHE_TYPE", "SOURCEMAP_DISK_CACHE_PATH", "SMTP_PASSWORD"} {
		overrides := map[string]string{}
		if err := addOverride(overrides, key+"=/var/lib/traceway"); err == nil || !strings.Contains(err.Error(), key) {
			t.Errorf("%s: got %v, want an error that names it", key, err)
		}
		if len(overrides) != 0 {
			t.Errorf("%s was refused but kept", key)
		}
	}
	run := &footprintRun{dir: "/scratch", overrides: map[string]string{"SQLITE_PATH": "/var/lib/traceway/traceway.db"}}
	if got := run.settings("1", "secret", 30)["SQLITE_PATH"]; got != "/scratch/traceway.db" {
		t.Errorf("the backend was given the database %s", got)
	}
	overrides := map[string]string{}
	for _, s := range []string{"SQLITE_CACHE_SIZE_MB=512", "GOMAXPROCS=1", "GOGC="} {
		if err := addOverride(overrides, s); err != nil {
			t.Errorf("%s was refused: %v", s, err)
		}
	}
	settings := (&footprintRun{overrides: overrides}).settings("1", "secret", 30)
	for key, want := range map[string]string{"SQLITE_CACHE_SIZE_MB": "512", "GOMAXPROCS": "1", "GOGC": ""} {
		if got, ok := settings[key]; !ok || got != want {
			t.Errorf("%s is %q, want %q", key, got, want)
		}
	}
	for _, s := range []string{"NOVALUE", "=x"} {
		if err := addOverride(overrides, s); err == nil {
			t.Errorf("%q was accepted", s)
		}
	}
}
