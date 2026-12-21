package logquery

import (
	"math"
	"slices"
	"testing"
	"time"
)

func TestOverlappingWindows(t *testing.T) {
	var samples []sample
	for i := range 1200 {
		samples = append(samples, sample{int64(i) * int64(time.Millisecond), float64((i * 37) % 109)})
	}
	ev := evaluator{times: []int64{501, 502, 600, 779, 900, 1199, 1600}}
	for _, fn := range []string{"sum_over_time", "avg_over_time", "stdvar_over_time", "min_over_time", "max_over_time", "quantile_over_time"} {
		points := ev.windows(t.Context(), &RangeAgg{Range: 500 * time.Millisecond, Func: fn, Param: 0.95}, samples)
		if len(points) != len(ev.times) {
			t.Fatalf("%s: %d points", fn, len(points))
		}
		for _, p := range points {
			var values []float64
			var sum, squares float64
			for _, s := range samples[p.T-499 : min(p.T+1, int64(len(samples)))] {
				values = append(values, s.value)
				sum += s.value
				squares += s.value * s.value
			}
			slices.Sort(values)
			n := float64(len(values))
			rank := 0.95 * (n - 1)
			i := int(rank)
			want := map[string]float64{
				"sum_over_time":      sum,
				"avg_over_time":      sum / n,
				"stdvar_over_time":   squares/n - sum*sum/n/n,
				"min_over_time":      values[0],
				"max_over_time":      values[len(values)-1],
				"quantile_over_time": values[i] + (rank-float64(i))*(values[i+1]-values[i]),
			}
			if !(math.Abs(p.F-want[fn]) <= 1e-8) {
				t.Errorf("%s at %d: %v want %v", fn, p.T, p.F, want[fn])
			}
		}
	}
}

func TestExpiredValuesDoNotAffectSums(t *testing.T) {
	ev := evaluator{times: []int64{0, 1}}
	for _, fn := range []string{"sum_over_time", "avg_over_time"} {
		got := ev.windows(t.Context(), &RangeAgg{Range: time.Millisecond, Func: fn}, []sample{{0, 1e16}, {1, 1}})
		if len(got) != 2 || got[1].F != 1 {
			t.Errorf("%s: %v", fn, got)
		}
	}
}

func TestWindowExtremes(t *testing.T) {
	ev := evaluator{times: []int64{0}}
	samples := make([]sample, 256)
	check := func(fn string, want float64) {
		t.Helper()
		got := ev.windows(t.Context(), &RangeAgg{Range: time.Second, Func: fn}, samples)[0].F
		if !(math.Abs(got-want) <= math.Abs(want)*1e-12 || math.IsNaN(got) && math.IsNaN(want)) {
			t.Errorf("%s: got %g, want %g", fn, got, want)
		}
	}
	for i := range samples {
		samples[i].value = 1e308
	}
	check("avg_over_time", 1e308)
	for i := range samples {
		samples[i].value = float64(i/128) * 1e153
	}
	check("stdvar_over_time", 2.5e305)
	for i := range samples {
		samples[i].value = math.NaN()
	}
	check("min_over_time", math.NaN())
	check("max_over_time", math.NaN())
	samples[10].value = 5
	check("min_over_time", 5)
	check("max_over_time", 5)
}

func TestNonfiniteWindows(t *testing.T) {
	ev := evaluator{times: []int64{0}}
	value := func(fn string, samples ...sample) float64 {
		return ev.windows(t.Context(), &RangeAgg{Range: time.Second, Func: fn}, samples)[0].F
	}
	for _, v := range []float64{math.Inf(1), math.Inf(-1), math.NaN()} {
		s := sample{value: v}
		for _, fn := range []string{"stdvar_over_time", "stddev_over_time"} {
			if got := value(fn, s); !math.IsNaN(got) {
				t.Errorf("%s(%v) = %v, want NaN", fn, v, got)
			}
		}
		if got := value("avg_over_time", s, s); got != v && !(math.IsNaN(v) && math.IsNaN(got)) {
			t.Errorf("average of two %v samples = %v", v, got)
		}
	}
	if got := value("avg_over_time", sample{value: math.Inf(1)}, sample{value: math.Inf(-1)}); !math.IsNaN(got) {
		t.Errorf("average of opposite infinities = %v, want NaN", got)
	}
}
