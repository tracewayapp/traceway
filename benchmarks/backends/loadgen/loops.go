package main

import (
	"slices"
	"sync"
	"time"
)

// result is a measured workload. Latencies are milliseconds of the requests that were answered with a 2xx.
type result struct {
	Phase         string         `json:"phase"`
	Seconds       float64        `json:"seconds"`
	OK            int            `json:"ok"`
	Errors        map[string]int `json:"errors"`
	ReqPerSec     float64        `json:"reqPerSec"`
	ItemsPerSec   float64        `json:"itemsPerSec"`
	P50           float64        `json:"p50"`
	P95           float64        `json:"p95"`
	P99           float64        `json:"p99"`
	P100          float64        `json:"p100"`
	StartedUnixMs int64          `json:"startedUnixMs"`
}

type tally struct {
	mu     sync.Mutex
	took   []time.Duration
	errors map[string]int
	items  int
}

func (t *tally) send(r *request, since time.Time) {
	problem, _ := send(r)
	took := time.Since(since)
	t.mu.Lock()
	defer t.mu.Unlock()
	if problem != "" {
		t.errors[problem]++
		return
	}
	t.took = append(t.took, took)
	t.items += r.items
}

func (t *tally) result(name string, start time.Time) result {
	elapsed := time.Since(start).Seconds()
	slices.Sort(t.took)
	at := func(share float64) float64 {
		if len(t.took) == 0 {
			return 0
		}
		rank := int(share*float64(len(t.took))+0.999999) - 1
		return float64(t.took[min(max(rank, 0), len(t.took)-1)].Microseconds()) / 1000
	}
	return result{name, elapsed, len(t.took), t.errors, float64(len(t.took)) / elapsed, float64(t.items) / elapsed,
		at(.5), at(.95), at(.99), at(1), start.UnixMilli()}
}

// closedLoop keeps the connections of a workload busy: each sends its next request when the last one is answered.
func closedLoop(w workload, seconds float64) result {
	t := tally{errors: map[string]int{}}
	var turn struct {
		sync.Mutex
		next int
	}
	start := time.Now()
	end := start.Add(time.Duration(seconds * float64(time.Second)))
	var wg sync.WaitGroup
	for range w.connections {
		wg.Go(func() {
			for time.Now().Before(end) {
				turn.Lock()
				r := w.pool[turn.next%len(w.pool)]
				turn.next++
				turn.Unlock()
				t.send(r, time.Now())
			}
		})
	}
	wg.Wait()
	return t.result(w.name, start)
}

// openLoop sends at a fixed rate whatever the server does. A request that had to wait took as long as since it was due.
func openLoop(name string, perSecond, seconds float64, pool []*request) result {
	t := tally{errors: map[string]int{}}
	start := time.Now()
	var wg sync.WaitGroup
	for i := range int(perSecond * seconds) {
		due := start.Add(time.Duration(float64(i) / perSecond * float64(time.Second)))
		time.Sleep(time.Until(due))
		r := pool[i%len(pool)]
		wg.Go(func() { t.send(r, due) })
	}
	wg.Wait()
	return t.result(name, start)
}
