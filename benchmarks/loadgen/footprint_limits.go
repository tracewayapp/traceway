package main

import (
	"bytes"
	"encoding/json"
	"fmt"
	"maps"
	"os"
	"slices"
	"strings"
)

// measurement is one value of a run. Key is its name in limits.json.
type measurement struct {
	Key   string  `json:"key"`
	Label string  `json:"label"`
	Value float64 `json:"value"`
	Unit  string  `json:"unit"`
}

// footprintLimit is one entry of limits.json. Measured is the highest value
// from at least five runs on GitHub runners.
// An entry without a limit explains in its note why the value has none.
type footprintLimit struct {
	Measured float64 `json:"measured"`
	Limit    float64 `json:"limit,omitempty"`
	Note     string  `json:"note,omitempty"`
}

type checkedValue struct {
	measurement
	footprintLimit
	Over bool `json:"over"`
}

// loadLimits reads the entries of one build.
func loadLimits(path, build string) (map[string]footprintLimit, error) {
	raw, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	var builds map[string]map[string]footprintLimit
	dec := json.NewDecoder(bytes.NewReader(raw))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&builds); err != nil {
		return nil, fmt.Errorf("%s: %w", path, err)
	}
	limits, ok := builds[build]
	if !ok {
		return nil, fmt.Errorf("%s has no limits for the %s build", path, build)
	}
	// Checked before the run, which takes minutes.
	for _, key := range slices.Sorted(maps.Keys(limits)) {
		if _, ok := footprintValues[key]; !ok {
			return nil, fmt.Errorf("%s: %s has %s, which is not a value of the run", path, build, key)
		}
		// checkLimits takes anything below zero for an entry without a limit.
		if limits[key].Limit < 0 {
			return nil, fmt.Errorf("%s: %s: %s has a negative limit", path, build, key)
		}
	}
	for _, key := range slices.Sorted(maps.Keys(footprintValues)) {
		if _, ok := limits[key]; !ok {
			return nil, fmt.Errorf("%s: %s has no entry for %s", path, build, key)
		}
	}
	return limits, nil
}

// checkLimits pairs every value with its limit and returns what fails the run.
// A value and an entry that do not match each other fail too: a renamed value
// would otherwise lose its limit without anyone noticing.
func checkLimits(values []measurement, limits map[string]footprintLimit) ([]checkedValue, []string) {
	checked := make([]checkedValue, 0, len(values))
	var failures []string
	seen := make(map[string]bool, len(values))
	for _, v := range values {
		seen[v.Key] = true
		limit, ok := limits[v.Key]
		c := checkedValue{measurement: v, footprintLimit: limit, Over: limit.Limit > 0 && v.Value > limit.Limit}
		checked = append(checked, c)
		switch {
		case !ok:
			failures = append(failures, fmt.Sprintf("%s (%s) has no entry in the limits file", v.Label, v.Key))
		case c.Over:
			failures = append(failures, fmt.Sprintf("%s is %.1f %s, over its limit of %.1f %s (baseline %.1f)",
				v.Label, v.Value, v.Unit, limit.Limit, v.Unit, limit.Measured))
		}
	}
	for _, key := range slices.Sorted(maps.Keys(limits)) {
		if !seen[key] {
			failures = append(failures, fmt.Sprintf("the limits file has %s, which this run did not measure", key))
		}
	}
	return checked, failures
}

func summaryMarkdown(r *footprintReport) string {
	var b strings.Builder
	fmt.Fprintf(&b, "## Memory and disk use: %s\n\n", r.Build)
	b.WriteString("| Value | Measured | Baseline | Limit | |\n|---|---:|---:|---:|---|\n")
	for _, v := range r.Values {
		baseline, limit, status := "", "", v.Note
		if v.Measured > 0 {
			baseline = fmt.Sprintf("%.1f", v.Measured)
		}
		if v.Limit > 0 {
			limit = fmt.Sprintf("%.1f", v.Limit)
			status = "ok"
		}
		if v.Over {
			status = "**over the limit**"
		}
		fmt.Fprintf(&b, "| %s | %.1f %s | %s | %s | %s |\n", v.Label, v.Value, v.Unit, baseline, limit, status)
	}
	b.WriteString("\nPeaks per stage. Limits on memory apply to anonymous memory only: the kernel can take mapped file pages back.\n\n")
	b.WriteString("| Stage | Anonymous | File-backed | Total | Disk | Took |\n|---|---:|---:|---:|---:|---:|\n")
	for _, s := range r.Stages {
		fmt.Fprintf(&b, "| %s | %.1f MB | %.1f MB | %.1f MB | %.1f MB | %.0f s |\n", s.Name, s.PeakAnonMB, s.PeakFileMB, s.PeakTotalMB, s.PeakDiskMB, s.Seconds)
	}
	if len(r.Failures) > 0 {
		b.WriteString("\nFailed:\n\n")
		for _, f := range r.Failures {
			fmt.Fprintf(&b, "- %s\n", f)
		}
	}
	return b.String()
}

// publishSummary prints the result and, in GitHub Actions, adds it to the job
// summary and marks each failure as an error of the run.
func publishSummary(r *footprintReport) error {
	summary := summaryMarkdown(r)
	fmt.Println(summary)
	if os.Getenv("GITHUB_ACTIONS") == "true" {
		for _, f := range r.Failures {
			fmt.Printf("::error title=Memory and disk use (%s)::%s\n", r.Build, f)
		}
	}
	path := os.Getenv("GITHUB_STEP_SUMMARY")
	if path == "" {
		return nil
	}
	f, err := os.OpenFile(path, os.O_APPEND|os.O_CREATE|os.O_WRONLY, 0o644)
	if err != nil {
		return err
	}
	if _, err := f.WriteString(summary + "\n"); err != nil {
		f.Close()
		return err
	}
	return f.Close()
}
