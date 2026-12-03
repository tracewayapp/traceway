package catalog

import (
	"crypto/sha256"
	"encoding/hex"
	"fmt"
	"math"
	"os"
	"path/filepath"
	"slices"
	"sort"
	"strings"

	"gopkg.in/yaml.v3"
)

// Model is one model as traceway-sre-agent runs it: through a coding tool
// that is installed and logged in on the machine (models.yaml).
type Model struct {
	// Key is the short name used on the command line (astra-6.2, opus).
	Key string `yaml:"-"`
	// Tool is the agent's agent.tool: codex, claude-code or opencode.
	Tool string `yaml:"tool"`
	// Model is passed to the tool as is. Never a floating alias.
	Model string `yaml:"model"`
	Label string `yaml:"label"`
	// Effort is the tool's reasoning effort. Empty uses the tool's default.
	Effort string `yaml:"effort"`
	// ExtraArgs are appended to the tool's command line (agent.extra_args).
	ExtraArgs []string `yaml:"extra_args"`
	// SchemaInPrompt runs a Codex model without --output-schema and gives it
	// the answer's schema in the prompt (agent.structured_output: false).
	// Some providers behind a custom model provider constrain every response
	// to the schema, so the model could never call a tool.
	SchemaInPrompt bool `yaml:"schema_in_prompt"`
	// Env is added to the environment the agent and the tool run in, for
	// settings a tool takes only from there (OpenCode's switches that keep
	// the user's own skills and config out).
	Env map[string]string `yaml:"env"`
	// Price is the model's list price. A run's cost is its token counts
	// times these, whatever login paid for it. Without a price, the cost is
	// what the coding tool reported, which for Codex is nothing.
	Price *Price `yaml:"price"`
}

// Price is a model's API list price in USD per million tokens.
type Price struct {
	Input       float64 `yaml:"input"`
	CachedInput float64 `yaml:"cached_input"`
	// CacheWrite is the price of input tokens written to the prompt cache.
	// Zero means they cost the same as other input tokens.
	CacheWrite float64 `yaml:"cache_write"`
	Output     float64 `yaml:"output"`
	// Source says where the numbers come from and when they were read.
	Source string `yaml:"source"`
}

// Cost prices a run's tokens. input counts every input token, of which cached
// were read from the prompt cache and cacheWrite were written to it. Reasoning
// tokens are output tokens and are already in output.
func (p *Price) Cost(input, cached, cacheWrite, output int) float64 {
	fresh := input - cached - cacheWrite
	if fresh < 0 {
		fresh = 0
	}
	write := p.CacheWrite
	if write == 0 {
		write = p.Input
	}
	return (float64(fresh)*p.Input + float64(cached)*p.CachedInput + float64(cacheWrite)*write + float64(output)*p.Output) / 1e6
}

// ID names the tool and the model, the way results record them.
func (m *Model) ID() string { return m.Tool + "/" + m.Model }

// Models is models.yaml.
type Models struct {
	Models map[string]*Model `yaml:"models"`
	// Digest is the SHA-256 of the file, recorded in every results header.
	Digest string `yaml:"-"`
}

// LoadModels reads models.yaml under root.
func LoadModels(root string) (*Models, error) {
	path := filepath.Join(root, "models.yaml")
	raw, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	var m Models
	dec := yaml.NewDecoder(strings.NewReader(string(raw)))
	dec.KnownFields(true)
	if err := dec.Decode(&m); err != nil {
		return nil, fmt.Errorf("%s: %w", path, err)
	}
	sum := sha256.Sum256(raw)
	m.Digest = hex.EncodeToString(sum[:])
	for k, a := range m.Models {
		a.Key = k
	}
	return &m, m.validate()
}

func (m *Models) validate() error {
	if len(m.Models) == 0 {
		return fmt.Errorf("models.yaml: models is empty")
	}
	for _, key := range m.Keys() {
		a := m.Models[key]
		if a.Tool != "codex" && a.Tool != "claude-code" && a.Tool != "opencode" {
			return fmt.Errorf("models.yaml: %s: tool must be codex, claude-code or opencode", key)
		}
		if a.Model == "" || strings.HasSuffix(a.Model, "latest") || floatingAliases[a.Model] {
			return fmt.Errorf("models.yaml: %s: model must be an exact model id, not an alias", key)
		}
		if a.Label == "" {
			return fmt.Errorf("models.yaml: %s: label is required", key)
		}
		if p := a.Price; p != nil && (p.Input <= 0 || p.Output <= 0 || p.CachedInput < 0 || p.CacheWrite < 0 || p.Source == "" ||
			!finite(p.Input, p.CachedInput, p.CacheWrite, p.Output)) {
			return fmt.Errorf("models.yaml: %s: price needs finite input, output and cache rates and a source", key)
		}
	}
	return nil
}

// floatingAliases are model names a coding tool resolves to whichever
// version is current, so a result under one would not say what it measured.
var floatingAliases = map[string]bool{"opus": true, "sonnet": true, "haiku": true, "fable": true, "default": true}

func finite(xs ...float64) bool {
	for _, x := range xs {
		if math.IsNaN(x) || math.IsInf(x, 0) {
			return false
		}
	}
	return true
}

// Keys returns the configured model keys, sorted.
func (m *Models) Keys() []string {
	keys := make([]string, 0, len(m.Models))
	for k := range m.Models {
		keys = append(keys, k)
	}
	sort.Strings(keys)
	return keys
}

// ParseModelList splits "astra-6.2,opus" and checks every key exists.
func (m *Models) ParseModelList(s string) ([]*Model, error) {
	var out []*Model
	for _, k := range strings.Split(s, ",") {
		k = strings.TrimSpace(k)
		if k == "" || slices.ContainsFunc(out, func(x *Model) bool { return x.Key == k }) {
			continue
		}
		a, ok := m.Models[k]
		if !ok {
			return nil, fmt.Errorf("unknown model %q (models.yaml has %s)", k, strings.Join(m.Keys(), ", "))
		}
		out = append(out, a)
	}
	if len(out) == 0 {
		return nil, fmt.Errorf("no models selected")
	}
	return out, nil
}
