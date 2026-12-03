package catalog

import (
	"math"
	"path/filepath"
	"runtime"
	"testing"
)

func evalsRoot(t *testing.T) string {
	t.Helper()
	_, file, _, _ := runtime.Caller(0)
	return filepath.Join(filepath.Dir(file), "..", "..")
}

// TestSelect: a selection is one unit per case, on the one arm there is.
func TestSelect(t *testing.T) {
	root := evalsRoot(t)
	cases, err := LoadCases(root)
	if err != nil {
		t.Fatal(err)
	}
	presets, err := LoadPresets(root)
	if err != nil {
		t.Fatal(err)
	}
	units, err := Select(cases, presets, Selection{Preset: "core"})
	if err != nil {
		t.Fatal(err)
	}
	if len(units) != len(cases) {
		t.Fatalf("core selects %d of %d cases", len(units), len(cases))
	}
	suites := map[string]int{}
	for _, u := range units {
		if u.Arm != Arm {
			t.Errorf("%s runs on %q, want %q", u.Case.ID, u.Arm, Arm)
		}
		suites[u.Case.Suite]++
	}
	for _, s := range Suites {
		if suites[s] == 0 {
			t.Errorf("no %s case is selected", s)
		}
	}
	smoke, err := Select(cases, presets, Selection{Preset: "smoke"})
	if err != nil || len(smoke) == 0 || len(smoke) >= len(units) {
		t.Fatalf("smoke selects %d cases (%v), want some and not all", len(smoke), err)
	}
	for _, u := range smoke {
		if !u.Case.HasTag("smoke") {
			t.Errorf("%s is in smoke without the tag", u.Case.ID)
		}
	}
	one, err := Select(cases, presets, Selection{Preset: "smoke", Cases: "perf-xs-*", Suites: "perf"})
	if err != nil || len(one) != 3 {
		t.Fatalf("a glob overrides the preset: got %d cases (%v), want 3", len(one), err)
	}
	for sel, want := range map[Selection]string{
		{Cases: "nope-*"}:                  "matches nothing",
		{Preset: "everything"}:             "unknown preset",
		{Suites: "chaos"}:                  "unknown suite",
		{Cases: "perf-*", Suites: "write"}: "selection is empty",
	} {
		if _, err := Select(cases, presets, sel); err == nil || !containsText(err.Error(), want) {
			t.Errorf("%+v: got %v, want an error about %q", sel, err, want)
		}
	}
}

func containsText(s, sub string) bool {
	for i := 0; i+len(sub) <= len(s); i++ {
		if s[i:i+len(sub)] == sub {
			return true
		}
	}
	return false
}

// TestModels: models.yaml loads, and every entry names a coding tool and an
// exact model.
func TestModels(t *testing.T) {
	models, err := LoadModels(evalsRoot(t))
	if err != nil {
		t.Fatal(err)
	}
	got, err := models.ParseModelList("astra-6.2, astra-6.2,opus")
	if err != nil {
		t.Fatal(err)
	}
	if len(got) != 2 || got[0].Key != "astra-6.2" || got[0].ID() != "codex/gpt-6.2-astra" || got[0].Tool != "codex" {
		t.Fatalf("parsed %+v", got)
	}
	if got[1].Tool != "claude-code" {
		t.Errorf("opus must run through claude-code, got %s", got[1].Tool)
	}
	if _, err := models.ParseModelList("no-such-model"); err == nil {
		t.Error("a model that is not in models.yaml must be refused")
	}
	if _, err := models.ParseModelList(" , "); err == nil {
		t.Error("an empty list must be refused")
	}
	for name, a := range map[string]*Model{
		"no tool":  {Model: "m", Label: "M"},
		"alias":    {Tool: "claude-code", Model: "opus-latest", Label: "M"},
		"no label": {Tool: "codex", Model: "m"},
		"bad tool": {Tool: "cursor", Model: "m", Label: "M"},
		"no model": {Tool: "codex", Label: "M"},
	} {
		if err := (&Models{Models: map[string]*Model{"x": a}}).validate(); err == nil {
			t.Errorf("%s: must be refused", name)
		}
	}
	if err := (&Models{}).validate(); err == nil {
		t.Error("an empty models.yaml must be refused")
	}
}

func TestPriceCost(t *testing.T) {
	// A real Claude Code run: 51 fresh input tokens, 57,390 written to the
	// cache, 1,585,222 read from it, 15,307 out. Claude Code reported $1.0825.
	opus := &Price{Input: 4, CachedInput: 0.20, CacheWrite: 8, Output: 20}
	if got := opus.Cost(51+57390+1585222, 1585222, 57390, 15307); got < 1.0824 || got > 1.0826 {
		t.Errorf("opus cost = %.4f, want 1.0825", got)
	}
	// No cache-write price: written tokens cost what other input does.
	astra := &Price{Input: 8, CachedInput: 0.40, Output: 40}
	if got := astra.Cost(1_000_000, 900_000, 0, 10_000); got < 1.5599 || got > 1.5601 {
		t.Errorf("astra cost = %.4f, want 1.56", got)
	}
	if got := astra.Cost(10, 50, 0, 0); got < 0 {
		t.Errorf("more cached than input must not go negative: %f", got)
	}
}

// TestModelsRejectAliasesAndNonFinitePrices: from the PR review.
func TestModelsRejectAliasesAndNonFinitePrices(t *testing.T) {
	m := &Models{Models: map[string]*Model{"opus": {Key: "opus", Tool: "claude-code", Model: "opus", Label: "Opus"}}}
	if err := m.validate(); err == nil {
		t.Error("a floating alias must be refused")
	}
	m.Models["opus"].Model = "claude-opus-5-5"
	m.Models["opus"].Price = &Price{Input: 4, Output: 20, CachedInput: math.NaN(), Source: "x"}
	if err := m.validate(); err == nil {
		t.Error("a NaN price must be refused")
	}
	m.Models["opus"].Price.CachedInput = 0.2
	if err := m.validate(); err != nil {
		t.Errorf("a valid entry: %v", err)
	}
}
