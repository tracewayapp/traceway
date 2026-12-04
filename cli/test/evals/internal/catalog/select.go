package catalog

import (
	"fmt"
	"os"
	"path"
	"path/filepath"
	"slices"
	"strings"

	"gopkg.in/yaml.v3"
)

// Preset selects cases (presets.yaml).
type Preset struct {
	Description string   `yaml:"description"`
	Tags        []string `yaml:"tags"`
}

// Presets is presets.yaml.
type Presets struct {
	Presets map[string]Preset `yaml:"presets"`
}

// LoadPresets reads presets.yaml under root.
func LoadPresets(root string) (*Presets, error) {
	raw, err := os.ReadFile(filepath.Join(root, "presets.yaml"))
	if err != nil {
		return nil, err
	}
	var p Presets
	dec := yaml.NewDecoder(strings.NewReader(string(raw)))
	dec.KnownFields(true)
	if err := dec.Decode(&p); err != nil {
		return nil, fmt.Errorf("presets.yaml: %w", err)
	}
	return &p, nil
}

// Selection is the user's case filter. Cases (when set) overrides Preset.
type Selection struct {
	Preset string
	Cases  string // comma-separated ids or globs
	Suites string // comma-separated
	Tags   string // comma-separated, all must match
}

// Unit is one case to run; the runner multiplies it by models and runs. Arm
// is always Arm.
type Unit struct {
	Case *Case
	Arm  string
}

func splitList(s string) []string {
	var out []string
	for _, p := range strings.Split(s, ",") {
		if p = strings.TrimSpace(p); p != "" {
			out = append(out, p)
		}
	}
	return out
}

// Select applies a selection to the loaded cases.
func Select(cases []*Case, presets *Presets, sel Selection) ([]Unit, error) {
	var preset *Preset
	if sel.Preset != "" {
		p, ok := presets.Presets[sel.Preset]
		if !ok {
			return nil, fmt.Errorf("unknown preset %q", sel.Preset)
		}
		preset = &p
	}
	globs := splitList(sel.Cases)
	suites := splitList(sel.Suites)
	tags := splitList(sel.Tags)
	for _, s := range suites {
		if !slices.Contains(Suites, s) {
			return nil, fmt.Errorf("unknown suite %q", s)
		}
	}
	var out []Unit
	matchedGlob := map[string]bool{}
	for _, c := range cases {
		if len(globs) > 0 {
			hit := false
			for _, g := range globs {
				if ok, _ := path.Match(g, c.ID); ok {
					hit, matchedGlob[g] = true, true
				}
			}
			if !hit {
				continue
			}
		} else if preset != nil && !hasAll(c, preset.Tags) {
			continue
		}
		if len(suites) > 0 && !slices.Contains(suites, c.Suite) {
			continue
		}
		if !hasAll(c, tags) {
			continue
		}
		out = append(out, Unit{Case: c, Arm: Arm})
	}
	for _, g := range globs {
		if !matchedGlob[g] {
			return nil, fmt.Errorf("case %q matches nothing", g)
		}
	}
	if len(out) == 0 {
		return nil, fmt.Errorf("the selection is empty")
	}
	return out, nil
}

func hasAll(c *Case, tags []string) bool {
	for _, t := range tags {
		if !c.HasTag(t) {
			return false
		}
	}
	return true
}
