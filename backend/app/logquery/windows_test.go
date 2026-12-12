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
			if math.Abs(p.F-want[fn]) > 1e-8 {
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
