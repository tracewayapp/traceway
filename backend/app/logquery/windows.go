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
	n, sum, min, max, mean, variance float64
}

// Combine population variances directly. Weight each factor before multiplying
// so large finite values need neither a finite sum nor a sum of squares.
func (a summary) merge(b summary) summary {
	n := a.n + b.n
	p, q := a.n/n, b.n/n
	delta := b.mean - a.mean
	mean := a.mean + delta*q
	if math.IsInf(delta, 0) || math.IsNaN(delta) {
		mean = a.mean*p + b.mean*q
	}
	if math.IsNaN(a.min) || b.min < a.min {
		a.min = b.min
	}
	if math.IsNaN(a.max) || b.max > a.max {
		a.max = b.max
	}
	return summary{
		n: n, sum: a.sum + b.sum, min: a.min, max: a.max, mean: mean,
		variance: a.variance*p + b.variance*q + (delta*p)*(delta*q),
	}
}

func singleValue(v float64) summary {
	// The deviation from the mean is zero for a finite sample and
	// undefined for NaN or infinity.
	return summary{n: 1, sum: v, min: v, max: v, mean: v, variance: v - v}
}

func (cache *windowStats) get(samples []sample, lo, hi, node int) summary {
	if hi-lo <= 128 {
		w := singleValue(samples[lo].value)
		for _, s := range samples[lo+1 : hi] {
			w = w.merge(singleValue(s.value))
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
	w := a.merge(b)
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
