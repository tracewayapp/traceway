package shared

import (
	"encoding/json"
	"errors"
	"fmt"
	"sort"
	"strings"
	"time"
)

// The resolutions a series read can ask for. Zero reads the points as stored; the
// others return one sample per series and step, which is what the ClickHouse rollups
// hold and what the embedded backends compute on the fly.
const (
	SeriesStepRaw    = 0
	SeriesStepMinute = 60
	SeriesStepHour   = 3600
	SeriesStepDay    = 86400
)

var SeriesSteps = []int{SeriesStepRaw, SeriesStepMinute, SeriesStepHour, SeriesStepDay}

// ErrTooManySamples is returned by a series read that would hold more samples than
// it was allowed.
var ErrTooManySamples = errors.New("too many samples")

// SeriesSelect asks for every series of the named point metrics inside a time range.
type SeriesSelect struct {
	Names       []string
	From        time.Time
	To          time.Time
	StepSeconds int
	Filters     []SeriesFilter
	// Counters names the metrics whose rollup sample is the bucket's largest value
	// (a counter only grows, so that is its last). Every other metric gets Pick.
	Counters   map[string]bool
	Pick       SeriesPick
	MaxSamples int
	// SeriesOnly returns each matching series once with no samples, for a lookup
	// of what labels exist. MaxSamples then bounds the series: up to MaxSamples+1
	// are returned, never ErrTooManySamples, so the caller can answer with the
	// first MaxSamples and say the answer was cut short.
	SeriesOnly bool
}

// SeriesPick is the value a rollup bucket of a gauge stands for.
type SeriesPick int

const (
	SeriesPickAvg SeriesPick = iota
	SeriesPickMin
	SeriesPickMax
)

// SeriesFilter keeps the series that have a tag equal to Value whose key matches
// Key. In Key an underscore stands for any one character, as in SQL LIKE, so a
// PromQL label written host_name finds the tag host.name; the caller matches the
// exact key again in Go. Value is never empty: a missing tag equals the empty
// string in PromQL, which a stored tag cannot be filtered on.
type SeriesFilter struct {
	Key   string
	Value string
}

// KeyIsExact reports whether Key can only match itself.
func (f SeriesFilter) KeyIsExact() bool {
	return !strings.Contains(f.Key, "_")
}

// KeyLikePattern is Key as a LIKE pattern with \ as its escape character: % and
// \ match themselves, _ stays the one-character wildcard.
func (f SeriesFilter) KeyLikePattern() string {
	return strings.NewReplacer(`\`, `\\`, `%`, `\%`).Replace(f.Key)
}

// KeyGlobPattern is Key as a case-sensitive SQLite GLOB pattern, _ becoming ?.
func (f SeriesFilter) KeyGlobPattern() string {
	return strings.NewReplacer(`*`, `[*]`, `?`, `[?]`, `[`, `[[]`, `_`, `?`).Replace(f.Key)
}

type SeriesSample struct {
	T int64 // Unix milliseconds
	V float64
}

type SeriesSamples struct {
	Name    string
	Tags    map[string]string
	Samples []SeriesSample
}

// SeriesCollector builds SeriesSamples from rows that arrive one sample at a time.
type SeriesCollector struct {
	maxSamples int
	samples    int
	series     map[string]*SeriesSamples
	order      []string
}

func NewSeriesCollector(maxSamples int) *SeriesCollector {
	return &SeriesCollector{maxSamples: maxSamples, series: make(map[string]*SeriesSamples)}
}

// Add appends one sample. tagsKey identifies the tag set (the stored JSON, for
// example) and tags is only called the first time a key is seen.
func (c *SeriesCollector) Add(name, tagsKey string, tags func() (map[string]string, error), t int64, v float64) error {
	c.samples++
	if c.maxSamples > 0 && c.samples > c.maxSamples {
		return ErrTooManySamples
	}
	key := name + "\x00" + tagsKey
	s, ok := c.series[key]
	if !ok {
		m, err := tags()
		if err != nil {
			return err
		}
		s = &SeriesSamples{Name: name, Tags: m}
		c.series[key] = s
		c.order = append(c.order, key)
	}
	s.Samples = append(s.Samples, SeriesSample{T: t, V: v})
	return nil
}

// Result returns every series with its samples in time order.
func (c *SeriesCollector) Result() []SeriesSamples {
	out := make([]SeriesSamples, 0, len(c.order))
	for _, key := range c.order {
		s := c.series[key]
		if !sort.SliceIsSorted(s.Samples, func(i, j int) bool { return s.Samples[i].T < s.Samples[j].T }) {
			sort.SliceStable(s.Samples, func(i, j int) bool { return s.Samples[i].T < s.Samples[j].T })
		}
		out = append(out, *s)
	}
	return out
}

// SeriesValue picks the sample of a rollup bucket: the one sel.Pick names for a
// minimum or maximum, else its largest value for a counter and its average for
// anything else. A raw point has the same value in all three.
func (sel SeriesSelect) SeriesValue(name string, avg, min, max float64) float64 {
	switch {
	case sel.Pick == SeriesPickMin:
		return min
	case sel.Counters[name], sel.Pick == SeriesPickMax:
		return max
	}
	return avg
}

// ValidSeriesStep reports an error for a step that is not one of SeriesSteps.
func ValidSeriesStep(step int) error {
	for _, s := range SeriesSteps {
		if s == step {
			return nil
		}
	}
	return fmt.Errorf("unsupported series step %d", step)
}

// DecodeSeriesTags reads the JSON tags column of the embedded backends.
func DecodeSeriesTags(raw string) (map[string]string, error) {
	tags := map[string]string{}
	if raw == "" || raw == "null" {
		return tags, nil
	}
	if err := json.Unmarshal([]byte(raw), &tags); err != nil {
		return nil, fmt.Errorf("metric tags %q: %w", raw, err)
	}
	return tags, nil
}
