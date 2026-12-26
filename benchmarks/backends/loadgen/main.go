// Command loadgen measures one Traceway server: it registers, stores the same rows on every server, warms the server up
// and then runs each workload. Every workload is one line of JSON on stdout.
package main

import (
	"encoding/json"
	"flag"
	"fmt"
	"os"
	"slices"
	"strings"
	"time"
)

var (
	target  = flag.String("target", "http://127.0.0.1:8087", "address of the server")
	seconds = flag.Float64("seconds", 10, "length of a measured workload")
	rate    = flag.Float64("rate", 60, "requests per second of the fixed-rate workload, which runs twice as long as the others")
	only    = flag.String("phases", "", "workloads to run, as parts of their names separated by |; all when empty")
	warm    = flag.Float64("warm", 0, "seconds to warm up each workload that is measured, without the fixed-rate one; 0 warms up all of them first")
)

func main() {
	flag.Parse()
	writes, reads := register()
	seed(reads)
	readLoads, uploads := readWorkloads(reads), uploadWorkloads(writes)

	if *warm > 0 {
		all := slices.DeleteFunc(append(readLoads, uploads...), func(w workload) bool { return !wanted(w.name) })
		for _, w := range all {
			closedLoop(w, *warm)
		}
		time.Sleep(time.Second)
		measure(all)
		return
	}

	warmUp(readLoads, uploads)
	if name := fmt.Sprintf("fixed %.0f requests per second", *rate); wanted(name) {
		announce(name)
		report(openLoop(name, *rate, *seconds*2, mixed(readLoads, uploads)))
	}
	measure(slices.DeleteFunc(append(readLoads, uploads...), func(w workload) bool { return !wanted(w.name) }))
}

// warmUp runs everything but the largest uploads for four seconds, so that a JVM has compiled what is measured.
func warmUp(reads, uploads []workload) {
	for _, w := range slices.Concat(reads, uploads[:3]) {
		w.connections = 8
		closedLoop(w, 4)
	}
	time.Sleep(2 * time.Second)
}

func measure(loads []workload) {
	for _, w := range loads {
		announce(w.name)
		report(closedLoop(w, *seconds))
		if w.pool[0].items > 0 {
			time.Sleep(time.Second)
		}
	}
}

func wanted(name string) bool {
	return slices.ContainsFunc(strings.Split(*only, "|"), func(part string) bool { return strings.Contains(name, part) })
}

// announce tells a profiler on the other end of stderr what starts now.
func announce(name string) { fmt.Fprintln(os.Stderr, "PHASE", name) }

func report(r result) {
	if err := json.NewEncoder(os.Stdout).Encode(r); err != nil {
		fail(err)
	}
}

func fail(why ...any) {
	fmt.Fprintln(os.Stderr, why...)
	os.Exit(1)
}
