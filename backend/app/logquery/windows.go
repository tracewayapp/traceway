package logquery

import (
	"math"
	"math/bits"
	"slices"
)

// Cache complete subtrees only. Subtracting a prefix would let an expired
// large value round away a small one still inside the window.
type windowStats map[int]summary

type summary struct {
	n, sum, min, max, mean, m2 float64
}

func (cache *windowStats) get(samples []sample, lo, hi, node int) summary {
	if hi-lo <= 128 {
		w := summary{min: samples[lo].value, max: samples[lo].value}
		for _, s := range samples[lo:hi] {
			w.n++
			w.sum += s.value
			w.min = math.Min(w.min, s.value)
			w.max = math.Max(w.max, s.value)
			delta := s.value - w.mean
			w.mean += delta / w.n
			w.m2 += delta * (s.value - w.mean)
		}
		return w
	}
	if w, ok := (*cache)[node]; ok && lo == 0 && hi == len(samples) {
		return w
	}
	mid := len(samples) / 2
	if hi <= mid {
		return cache.get(samples[:mid], lo, hi, node*2)
	}
	if lo >= mid {
		return cache.get(samples[mid:], lo-mid, hi-mid, node*2+1)
	}
	a := cache.get(samples[:mid], lo, mid, node*2)
	b := cache.get(samples[mid:], 0, hi-mid, node*2+1)
	// Parallel variance formula for two disjoint sets.
	n, delta := a.n+b.n, b.mean-a.mean
	w := summary{
		n: n, sum: a.sum + b.sum,
		min: math.Min(a.min, b.min), max: math.Max(a.max, b.max),
		mean: a.mean + delta*b.n/n,
		m2:   a.m2 + b.m2 + delta*delta*a.n*b.n/n,
	}
	if lo == 0 && hi == len(samples) {
		if *cache == nil {
			*cache = windowStats{}
		}
		(*cache)[node] = w
	}
	return w
}

// Sort once per series. Leaves count active samples of each value, and
// internal nodes count their children so a rank lookup takes logarithmic time.
type windowRanks struct {
	values []float64
	counts []int32
	lo, hi int
}

func newWindowRanks(samples []sample) *windowRanks {
	values := make([]float64, len(samples))
	for i, s := range samples {
		values[i] = s.value
	}
	slices.Sort(values)
	values = slices.Compact(values)
	leaves := 1 << bits.Len(uint(len(values)-1))
	return &windowRanks{values: values, counts: make([]int32, 2*leaves)}
}

func (r *windowRanks) update(value float64, delta int32) {
	i, _ := slices.BinarySearch(r.values, value)
	for node := len(r.counts)/2 + i; node > 0; node /= 2 {
		r.counts[node] += delta
	}
}

func (r *windowRanks) at(rank int) float64 {
	node := 1
	for node < len(r.counts)/2 {
		node *= 2
		if left := int(r.counts[node]); rank >= left {
			rank -= left
			node++
		}
	}
	return r.values[node-len(r.counts)/2]
}

func (r *windowRanks) quantile(samples []sample, lo, hi int, q float64) float64 {
	for ; r.lo < min(lo, r.hi); r.lo++ {
		r.update(samples[r.lo].value, -1)
	}
	r.lo = lo
	for r.hi = max(lo, r.hi); r.hi < hi; r.hi++ {
		r.update(samples[r.hi].value, 1)
	}
	rank := q * float64(hi-lo-1)
	lower := int(rank)
	weight := rank - float64(lower)
	if weight == 0 {
		return r.at(lower)
	}
	return r.at(lower)*(1-weight) + r.at(lower+1)*weight
}
