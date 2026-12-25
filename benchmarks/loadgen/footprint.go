package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"io/fs"
	"maps"
	"net"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"slices"
	"strings"
	"syscall"
	"time"
)

// The footprint run answers one question: does this build of the backend need
// more memory or disk than it used to, for the same work? The work is a fixed
// number of rows and reads, never a duration, so a slow machine does not change
// the result. The one exception is SQLite's write-ahead log during ingest, which
// a slow disk keeps from being reused. limits.json belongs to exactly these numbers and those in
// footprintLoads: change one and the limits have to be measured again.
const (
	footprintExpiredPart = 0.9
	footprintExpiredAge  = 3 * 24 * time.Hour
	footprintReadWindow  = 4 * 24 * time.Hour
	footprintReadRounds  = 5
	footprintReadClients = 4
	// The first rows of each load, which the replay is measured on. Their log is
	// 12 MB on DuckDB, which empties it at 16 MB.
	footprintFirstRows   = 8_000
	footprintFirstLogMin = 8 * 1024 * 1024

	footprintStartTimeout = time.Minute
	footprintPassTimeout  = 6 * time.Minute
	footprintStopTimeout  = time.Minute
	footprintIdleSettle   = 5 * time.Second

	retentionPassDone = "Telemetry retention pass finished"
)

// footprintMemorySettings pin what the backend otherwise derives from the
// machine or leaves at a default. One stage runs without them.
var footprintMemorySettings = map[string]string{
	"SQLITE_CACHE_SIZE_MB": "32",
	"DUCKDB_MEMORY_LIMIT":  "512MB",
	"DUCKDB_THREADS":       "2",
}

// footprintValues is what a run measures, by its name in limits.json.
var footprintValues = map[string]struct{ label, unit string }{
	"idle_memory_mb":                          {"Idle memory, empty database", "MB"},
	"replay_peak_memory_mb":                   {"Peak memory of a restart that replays the first rows", "MB"},
	"ingest_peak_memory_mb":                   {"Peak memory during ingest", "MB"},
	"ingest_peak_disk_mb":                     {"Peak disk use during ingest", "MB"},
	"reads_peak_memory_mb":                    {"Peak memory during dashboard reads", "MB"},
	"restart_default_settings_peak_memory_mb": {"Peak memory after a restart, default settings", "MB"},
	"filled_disk_mb":                          {"Disk use after ingest, write-ahead log emptied", "MB"},
	"retention_peak_memory_mb":                {"Peak memory during retention", "MB"},
	"retained_disk_mb":                        {"Disk use after retention", "MB"},
	"retained_disk_percent":                   {"Share of the disk use left after retention", "%"},
}

type footprintStage struct {
	Name        string  `json:"name"`
	PeakAnonMB  float64 `json:"peakAnonMb"`
	PeakFileMB  float64 `json:"peakFileMb"`
	PeakTotalMB float64 `json:"peakTotalMb"`
	PeakDiskMB  float64 `json:"peakDiskMb"`
	Seconds     float64 `json:"seconds"`
}

type footprintReport struct {
	Build    string           `json:"build"`
	Settings []string         `json:"settings"`
	Stages   []footprintStage `json:"stages"`
	Values   []checkedValue   `json:"values"`
	Failures []string         `json:"failures"`
}

type footprintRun struct {
	cfg       config
	client    *http.Client
	binary    string
	build     string
	dir       string
	overrides map[string]string

	backend *backendProcess
	starts  int
	stages  []footprintStage
	values  []measurement
}

// runFootprint returns the exit code: 1 when a value is over its limit or the
// run could not be completed, 2 for wrong flags.
func runFootprint(args []string) int {
	fs := flag.NewFlagSet("footprint", flag.ContinueOnError)
	binary := fs.String("binary", "", "Backend binary to measure (required)")
	build := fs.String("build", "", "Which build the binary is, as named in the limits file: sqlite | duckdb (required)")
	limitsPath := fs.String("limits", "", "Path to limits.json (required)")
	reportOut := fs.String("report-out", "", "Path to write the JSON report")
	overrides := map[string]string{}
	fs.Func("env", "KEY=VALUE for the backend, over the fixed settings. Repeatable. The limits were measured without any.", func(s string) error {
		return addOverride(overrides, s)
	})
	if err := fs.Parse(args); err != nil {
		return 2
	}
	if *binary == "" || *limitsPath == "" || *build == "" {
		fmt.Fprintln(os.Stderr, "footprint needs --binary, --build and --limits")
		return 2
	}
	if _, err := os.Stat("/proc/self/status"); err != nil {
		fmt.Fprintln(os.Stderr, "footprint reads the backend's memory from /proc, so it runs on Linux only")
		return 2
	}

	ctx, cancel := signal.NotifyContext(context.Background(), syscall.SIGINT, syscall.SIGTERM)
	defer cancel()

	report, err := measureFootprint(ctx, *binary, *build, *limitsPath, overrides)
	if err != nil {
		fmt.Fprintf(os.Stderr, "footprint: %v\n", err)
		return 1
	}
	if *reportOut != "" {
		encoded, err := json.MarshalIndent(report, "", "  ")
		if err == nil {
			err = os.WriteFile(*reportOut, append(encoded, '\n'), 0o644)
		}
		if err != nil {
			fmt.Fprintf(os.Stderr, "footprint: write report: %v\n", err)
			return 1
		}
	}
	if err := publishSummary(report); err != nil {
		fmt.Fprintf(os.Stderr, "footprint: write summary: %v\n", err)
		return 1
	}
	if len(report.Failures) > 0 {
		return 1
	}
	return 0
}

// footprintTunable is what --env accepts. The backend deletes expired rows, files and
// cache entries as soon as it starts, and the report lists the settings, so nothing
// that names a place or holds a secret belongs here.
var footprintTunable = []string{
	"DUCKDB_CHECKPOINT_THRESHOLD",
	"DUCKDB_MEMORY_LIMIT",
	"DUCKDB_THREADS",
	"GOGC",
	"GOMAXPROCS",
	"GOMEMLIMIT",
	"INGEST_ADMISSION_WAIT_SECONDS",
	"INGEST_MAX_CONCURRENT",
	"INGEST_PREFETCH_BUDGET_MB",
	"SQLITE_CACHE_SIZE_MB",
}

func addOverride(overrides map[string]string, s string) error {
	key, value, ok := strings.Cut(s, "=")
	if !ok || key == "" {
		return errors.New("expected KEY=VALUE")
	}
	if !slices.Contains(footprintTunable, key) {
		return fmt.Errorf("%s is not one of the settings the run can change: %s", key, strings.Join(footprintTunable, ", "))
	}
	overrides[key] = value
	return nil
}

func measureFootprint(ctx context.Context, binary, build, limitsPath string, overrides map[string]string) (*footprintReport, error) {
	limits, err := loadLimits(limitsPath, build)
	if err != nil {
		return nil, err
	}
	binary, err = filepath.Abs(binary)
	if err != nil {
		return nil, err
	}
	dir, err := os.MkdirTemp("", "traceway-footprint-")
	if err != nil {
		return nil, err
	}
	defer os.RemoveAll(dir)

	port, err := freePort()
	if err != nil {
		return nil, err
	}
	run := &footprintRun{
		cfg:       config{target: "http://127.0.0.1:" + port, healthToken: randomSecret()},
		client:    &http.Client{Timeout: 2 * time.Minute},
		binary:    binary,
		build:     build,
		dir:       dir,
		overrides: overrides,
	}
	fixed := run.settings(port, randomSecret(), 30)
	defaults := maps.Clone(fixed)
	for key := range footprintMemorySettings {
		delete(defaults, key)
	}
	expiring := maps.Clone(fixed)
	expiring["SQLITE_RETENTION_DAYS"] = "1"

	if err := run.measure(ctx, fixed, defaults, expiring); err != nil {
		if run.backend != nil {
			fmt.Fprintf(os.Stderr, "--- end of the backend's log ---\n%s\n---\n", run.backend.logTail(4000))
			run.backend.kill()
		}
		return nil, err
	}

	report := &footprintReport{Build: build, Stages: run.stages}
	for _, key := range slices.Sorted(maps.Keys(fixed)) {
		if key != "JWT_SECRET" && key != "HEALTH_DEEP_TOKEN" {
			report.Settings = append(report.Settings, key+"="+fixed[key])
		}
	}
	report.Values, report.Failures = checkLimits(run.values, limits)
	return report, nil
}

func (r *footprintRun) settings(port, jwtSecret string, retentionDays int) map[string]string {
	env := map[string]string{
		"GIN_MODE":              "release",
		"GOMAXPROCS":            "2",
		"INGEST_MAX_CONCURRENT": "4",
	}
	maps.Copy(env, footprintMemorySettings)
	maps.Copy(env, r.overrides)
	// Last, so that nothing above can point the backend at data from before the run.
	maps.Copy(env, map[string]string{
		"PATH":                  os.Getenv("PATH"),
		"HOME":                  r.dir,
		"TMPDIR":                r.dir,
		"DB_TYPE":               "sqlite",
		"SQLITE_PATH":           filepath.Join(r.dir, "traceway.db"),
		"STORAGE_TYPE":          "local",
		"STORAGE_PATH":          filepath.Join(r.dir, "storage"),
		"PORTS":                 port,
		"JWT_SECRET":            jwtSecret,
		"HEALTH_DEEP_TOKEN":     r.cfg.healthToken,
		"SQLITE_RETENTION_DAYS": fmt.Sprint(retentionDays),
	})
	return env
}

func (r *footprintRun) measure(ctx context.Context, fixed, defaults, expiring map[string]string) error {
	if err := r.stage("Start, empty database", func() error {
		if err := r.start(ctx, fixed); err != nil {
			return err
		}
		return sleep(ctx, footprintIdleSettle)
	}); err != nil {
		return err
	}
	r.add("idle_memory_mb", megabytes(r.backend.currentMemory().Anon))

	if err := r.register(ctx); err != nil {
		return fmt.Errorf("register: %w", err)
	}
	// A restart replays the write-ahead log. After a large ingest the size of that
	// log and the layout of the tables are chance: on DuckDB the peak was anywhere
	// from 23 to 143 MB. So the replay is measured before it, where the log holds
	// the same rows in every run.
	if err := r.stage("First rows", func() error { return r.ingestFirst(ctx) }); err != nil {
		return err
	}
	if size := r.telemetryLog(); size < footprintFirstLogMin {
		return fmt.Errorf("the write-ahead log holds %.1f MB after the first rows, so the restart has too little to replay: the store emptied it, or footprintFirstRows is too small", megabytes(size))
	}
	if err := r.stage("Restart that replays the first rows", func() error { return r.restart(ctx, fixed) }); err != nil {
		return err
	}
	r.add("replay_peak_memory_mb", r.lastStage().PeakAnonMB)

	if err := r.stage("Ingest", func() error { return r.ingest(ctx) }); err != nil {
		return err
	}
	r.add("ingest_peak_memory_mb", r.lastStage().PeakAnonMB)
	r.add("ingest_peak_disk_mb", r.lastStage().PeakDiskMB)

	// No limit, for the reason above. Its retention pass empties the log, so that
	// the reads can start in a process that had nothing to replay.
	if err := r.stage("Restart after ingest", func() error { return r.restart(ctx, fixed) }); err != nil {
		return err
	}
	if err := r.stage("Dashboard reads", func() error {
		if err := r.restart(ctx, fixed); err != nil {
			return err
		}
		return r.read(ctx)
	}); err != nil {
		return err
	}
	r.add("reads_peak_memory_mb", r.lastStage().PeakAnonMB)
	stored, err := r.countRows(ctx)
	if err != nil {
		return err
	}

	if err := r.stage("Restart, default memory settings", func() error { return r.restart(ctx, defaults) }); err != nil {
		return err
	}
	r.add("restart_default_settings_peak_memory_mb", r.lastStage().PeakAnonMB)
	// Read after a retention pass, which empties the write-ahead log, so the size
	// does not depend on when the store last checkpointed.
	filled := r.telemetryDisk()
	r.add("filled_disk_mb", megabytes(filled))

	if err := r.stage("Retention expires 90% of the rows", func() error { return r.restart(ctx, expiring) }); err != nil {
		return err
	}
	r.add("retention_peak_memory_mb", r.lastStage().PeakAnonMB)
	kept := r.telemetryDisk()
	r.add("retained_disk_mb", megabytes(kept))
	r.add("retained_disk_percent", 100*float64(kept)/float64(filled))
	left, err := r.countRows(ctx)
	if err != nil {
		return err
	}
	if err := checkRows(stored, left); err != nil {
		return err
	}

	return r.backend.stop(footprintStopTimeout)
}

func (r *footprintRun) stage(name string, work func() error) error {
	fmt.Fprintf(stderrPrefix(), "footprint [%s]: %s\n", r.build, name)
	if r.backend != nil {
		r.backend.resetPeak()
	}
	begin := time.Now()
	if err := work(); err != nil {
		return fmt.Errorf("%s: %w", name, err)
	}
	// A restart can be over before the sampler has seen its peak.
	r.backend.sampleOnce()
	peak, peakDisk := r.backend.peakUse()
	r.stages = append(r.stages, footprintStage{
		Name:        name,
		PeakAnonMB:  megabytes(peak.Anon),
		PeakFileMB:  megabytes(peak.File),
		PeakTotalMB: megabytes(peak.Total),
		PeakDiskMB:  megabytes(peakDisk),
		Seconds:     time.Since(begin).Seconds(),
	})
	return nil
}

func (r *footprintRun) lastStage() footprintStage {
	return r.stages[len(r.stages)-1]
}

func (r *footprintRun) add(key string, value float64) {
	about := footprintValues[key]
	r.values = append(r.values, measurement{Key: key, Label: about.label, Value: value, Unit: about.unit})
}

// start returns once the backend answers and its first retention pass is over.
func (r *footprintRun) start(ctx context.Context, settings map[string]string) error {
	env := make([]string, 0, len(settings))
	for key, value := range settings {
		env = append(env, key+"="+value)
	}
	r.starts++
	backend, err := startBackend(r.binary, r.dir, filepath.Join(r.dir, fmt.Sprintf("backend-%d.log", r.starts)), env, r.telemetryDisk)
	if err != nil {
		return err
	}
	r.backend = backend
	if err := backend.waitHealthy(ctx, r.client, r.cfg.target, footprintStartTimeout); err != nil {
		return err
	}
	return backend.waitForLog(ctx, retentionPassDone, footprintPassTimeout)
}

func (r *footprintRun) restart(ctx context.Context, settings map[string]string) error {
	if err := r.backend.stop(footprintStopTimeout); err != nil {
		return err
	}
	return r.start(ctx, settings)
}

// register creates the first user, as scripts/seed-project.sh does.
func (r *footprintRun) register(ctx context.Context) error {
	body, err := json.Marshal(map[string]string{
		"email":            "footprint@example.com",
		"name":             "footprint",
		"password":         randomSecret(),
		"organizationName": "footprint",
		"timezone":         "UTC",
		"projectName":      "footprint",
		"framework":        "custom",
	})
	if err != nil {
		return err
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, r.cfg.target+"/api/register", bytes.NewReader(body))
	if err != nil {
		return err
	}
	req.Header.Set("Content-Type", "application/json")
	resp, err := r.client.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	answer, err := io.ReadAll(resp.Body)
	if err != nil {
		return err
	}
	if resp.StatusCode >= 300 {
		return fmt.Errorf("status %d: %.200s", resp.StatusCode, answer)
	}
	var created struct {
		Token   string `json:"token"`
		Project struct {
			ID    string `json:"id"`
			Token string `json:"token"`
		} `json:"project"`
	}
	if err := json.Unmarshal(answer, &created); err != nil {
		return err
	}
	if created.Token == "" || created.Project.ID == "" || created.Project.Token == "" {
		return errors.New("the answer has no session or project token")
	}
	r.cfg.jwt = created.Token
	r.cfg.projectId = created.Project.ID
	r.cfg.projectToken = created.Project.Token
	return nil
}

// ingestFirst sends rows that expire, because an instance stores its oldest rows
// first. It uses one client, so that the batches arrive in the same order in every
// run.
func (r *footprintRun) ingestFirst(ctx context.Context) error {
	at := time.Now().UTC().Add(-footprintExpiredAge)
	for _, load := range footprintLoads {
		load.clients = 1
		if err := sendRows(ctx, r.client, r.cfg, load, footprintFirstRows, at); err != nil {
			return err
		}
	}
	return r.checkHealth(ctx)
}

// ingest sends the rows that ingestFirst has not.
func (r *footprintRun) ingest(ctx context.Context) error {
	now := time.Now().UTC()
	for _, load := range footprintLoads {
		expired := int(float64(load.rows) * footprintExpiredPart)
		if err := sendRows(ctx, r.client, r.cfg, load, expired-footprintFirstRows, now.Add(-footprintExpiredAge)); err != nil {
			return err
		}
		if err := sendRows(ctx, r.client, r.cfg, load, load.rows-expired, now); err != nil {
			return err
		}
	}
	return r.checkHealth(ctx)
}

func (r *footprintRun) checkHealth(ctx context.Context) error {
	_, health := fetchDeepHealth(ctx, r.cfg, r.client)
	if !health.Reachable {
		return errors.New("/api/health/deep did not answer")
	}
	if health.DroppedRowsTotal > 0 || health.InsertFailures > 0 {
		return fmt.Errorf("the backend dropped %d rows and failed %d inserts", health.DroppedRowsTotal, health.InsertFailures)
	}
	return nil
}

func (r *footprintRun) read(ctx context.Context) error {
	now := time.Now().UTC()
	reads := slices.Concat(endpointSetForSignal("spans"), endpointSetForSignal("logs"), endpointSetForSignal("metrics"))
	return inParallel(ctx, footprintReadClients, footprintReadRounds*len(reads), func(ctx context.Context, i int) error {
		ep := reads[i%len(reads)]
		window := footprintReadWindow
		if ep.Name == "logs-body-search" {
			// The API refuses a body search over a longer range.
			window = 24 * time.Hour
		}
		if _, err := readEndpoint(ctx, r.client, r.cfg, ep, now.Add(-window).Format(time.RFC3339), now.Format(time.RFC3339)); err != nil {
			return fmt.Errorf("%s: %w", ep.Name, err)
		}
		return nil
	})
}

type storedRows struct {
	logs     int64
	spans    int64
	requests int64
}

// countRows asks the dashboard's own endpoints. A failed delete is only reported
// through self-monitoring, so a retention pass that expired nothing looks like any
// other from outside.
func (r *footprintRun) countRows(ctx context.Context) (storedRows, error) {
	var logs, spans struct {
		Pagination struct {
			Total int64 `json:"total"`
		} `json:"pagination"`
	}
	if err := r.query(ctx, "/api/logs", &logs); err != nil {
		return storedRows{}, err
	}
	if err := r.query(ctx, "/api/spans/search", &spans); err != nil {
		return storedRows{}, err
	}
	var endpoints struct {
		Data []struct {
			Count int64 `json:"count"`
		} `json:"data"`
	}
	if err := r.query(ctx, "/api/endpoints/grouped", &endpoints); err != nil {
		return storedRows{}, err
	}
	rows := storedRows{logs: logs.Pagination.Total, spans: spans.Pagination.Total}
	for _, e := range endpoints.Data {
		rows.requests += e.Count
	}
	return rows, nil
}

func (r *footprintRun) query(ctx context.Context, path string, answer any) error {
	now := time.Now().UTC()
	req, err := buildPostJSON(path, func(from, to string) map[string]any {
		return map[string]any{"fromDate": from, "toDate": to, "pagination": map[string]int{"page": 1, "pageSize": 50}}
	})(r.cfg, now.Add(-footprintReadWindow).Format(time.RFC3339), now.Format(time.RFC3339), ctx)
	if err != nil {
		return err
	}
	req.Header.Set("Authorization", "Bearer "+r.cfg.jwt)
	resp, err := r.client.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("%s: status %d", path, resp.StatusCode)
	}
	return json.NewDecoder(resp.Body).Decode(answer)
}

// checkRows refuses a run whose numbers would mean nothing. Only log records have a
// known count: a new project drops healthy health checks, and with them some spans.
func checkRows(stored, left storedRows) error {
	for _, load := range footprintLoads {
		if load.sender.Name() == "logs" && stored.logs != int64(load.rows) {
			return fmt.Errorf("%d log records stored, %d sent", stored.logs, load.rows)
		}
	}
	const kept = 1 - footprintExpiredPart
	for _, rows := range []struct {
		name         string
		stored, left int64
	}{
		{"log records", stored.logs, left.logs},
		{"spans", stored.spans, left.spans},
		{"requests", stored.requests, left.requests},
	} {
		if rows.stored == 0 {
			return fmt.Errorf("no %s stored", rows.name)
		}
		// Half to twice the share, so that this never depends on the exact split.
		if share := float64(rows.left) / float64(rows.stored); share < kept/2 || share > kept*2 {
			return fmt.Errorf("retention left %d of %d %s", rows.left, rows.stored, rows.name)
		}
	}
	return nil
}

// telemetryDisk is everything the telemetry store keeps on disk: the database, its
// write-ahead log and, on DuckDB, what it spills. Files come and go while the
// backend runs, so one that is gone counts as nothing.
func (r *footprintRun) telemetryDisk() int64 {
	var total int64
	_ = filepath.WalkDir(r.dir, func(path string, entry fs.DirEntry, err error) error {
		if err != nil || path == r.dir {
			return nil
		}
		relative, _ := filepath.Rel(r.dir, path)
		if !strings.HasPrefix(relative, "traceway_telemetry") {
			if entry.IsDir() {
				return filepath.SkipDir
			}
			return nil
		}
		if info, err := entry.Info(); err == nil && !entry.IsDir() {
			total += info.Size()
		}
		return nil
	})
	return total
}

func (r *footprintRun) telemetryLog() int64 {
	var total int64
	// traceway_telemetry.db-wal or traceway_telemetry.duckdb.wal
	logs, _ := filepath.Glob(filepath.Join(r.dir, "traceway_telemetry*wal"))
	for _, path := range logs {
		if info, err := os.Stat(path); err == nil {
			total += info.Size()
		}
	}
	return total
}

func megabytes(n int64) float64 { return float64(n) / (1024 * 1024) }

func sleep(ctx context.Context, d time.Duration) error {
	select {
	case <-time.After(d):
		return nil
	case <-ctx.Done():
		return ctx.Err()
	}
}

func freePort() (string, error) {
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return "", err
	}
	defer l.Close()
	_, port, err := net.SplitHostPort(l.Addr().String())
	return port, err
}

func randomSecret() string {
	raw := make([]byte, 32)
	_, _ = rand.Read(raw)
	return hex.EncodeToString(raw)
}
