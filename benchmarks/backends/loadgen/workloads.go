package main

import (
	"encoding/json"
	"math/rand"
	"slices"
	"sync"
	"time"
)

type workload struct {
	name        string
	connections int
	pool        []*request
}

// project is where a workload reads or writes. Uploads go to another project than reads, so reads always find the same rows.
type project struct {
	ID    string `json:"id"`
	Token string `json:"token"`
	jwt   string
}

func register() (writes, reads project) {
	var account struct {
		Token   string  `json:"token"`
		Project project `json:"project"`
	}
	call("POST", "/api/register", "", map[string]any{"email": "bench@example.com", "name": "bench", "password": "bench-pw-not-secret-12345",
		"organizationName": "bench", "timezone": "UTC", "projectName": "writes", "framework": "custom"}, &account)
	var created struct {
		project
		Project *project `json:"project"`
	}
	call("POST", "/api/projects?projectId="+account.Project.ID, account.Token, map[string]any{"name": "reads", "framework": "custom"}, &created)
	writes, reads = account.Project, created.project
	if created.Project != nil {
		reads = *created.Project
	}
	writes.jwt, reads.jwt = account.Token, account.Token
	return writes, reads
}

// uploads builds n OTLP requests of size items. The same seed gives the same items on every server.
func uploads(s signalSender, n, size int, seed int64, token string) []*request {
	out := make([]*request, n)
	var wg sync.WaitGroup
	for w := range 4 {
		wg.Go(func() {
			for i := w; i < n; i += 4 {
				raw, err := s.BuildBody(rand.New(rand.NewSource(seed+int64(i))), size)
				if err != nil {
					fail(err)
				}
				zipped, err := gzipCompress(raw)
				if err != nil {
					fail(err)
				}
				out[i] = &request{method: "POST", path: s.Path(), token: token, body: zipped, otlp: true, items: size}
			}
		})
	}
	wg.Wait()
	return out
}

// seed stores 100,000 logs, 50,000 spans and 50,000 points, and sends again what the server had no room for.
func seed(p project) {
	left := slices.Concat(uploads(logsSender{}, 200, 500, 1, p.Token), uploads(spansSender{}, 100, 500, 2, p.Token),
		uploads(metricsSender{}, 100, 500, 3, p.Token))
	for range 20 {
		if left = sendAll(left, 4); len(left) == 0 {
			return
		}
	}
	fail("seeding failed")
}

func sendAll(all []*request, connections int) (refused []*request) {
	var mu sync.Mutex
	var wg sync.WaitGroup
	slots := make(chan struct{}, connections)
	for _, r := range all {
		slots <- struct{}{}
		wg.Go(func() {
			defer func() { <-slots }()
			if problem, _ := send(r); problem != "" {
				mu.Lock()
				defer mu.Unlock()
				refused = append(refused, r)
			}
		})
	}
	wg.Wait()
	return refused
}

func readWorkloads(p project) []workload {
	now := time.Now().UTC()
	from, to := now.Add(-time.Hour).Format(time.RFC3339), now.Add(5*time.Minute).Format(time.RFC3339)
	of := "?projectId=" + p.ID
	list := func(orderBy string) map[string]any {
		return map[string]any{"fromDate": from, "toDate": to, "orderBy": orderBy, "sortDirection": "desc",
			"pagination": map[string]any{"page": 1, "pageSize": 50}}
	}
	var stored struct {
		Metrics []struct {
			Name string `json:"name"`
		} `json:"metrics"`
	}
	call("GET", "/api/metrics/discover"+of+"&from="+from+"&to="+to, p.jwt, nil, &stored)
	if len(stored.Metrics) == 0 {
		fail("the server lists no metrics")
	}
	chart := map[string]any{"from": from, "to": to, "intervalMinutes": 1,
		"queries": []any{map[string]any{"name": stored.Metrics[0].Name, "aggregation": "avg"}}}

	return []workload{
		read("read projects list", "GET", "/api/projects"+of, p.jwt, nil),
		read("read logs, latest 50", "POST", "/api/logs"+of, p.jwt, list("timestamp")),
		read("read endpoints, p50 to p99", "POST", "/api/endpoints/grouped"+of, p.jwt, list("count")),
		read("read metric chart", "POST", "/api/metrics/query"+of, p.jwt, chart),
	}
}

func read(name, method, path, jwt string, body any) workload {
	r := &request{method: method, path: path, token: jwt}
	if body != nil {
		raw, err := json.Marshal(body)
		if err != nil {
			fail(err)
		}
		r.body = raw
	}
	if problem, answer := send(r); problem != "" {
		fail(name, problem, string(answer))
	}
	return workload{name, 8, []*request{r}}
}

func uploadWorkloads(p project) []workload {
	return []workload{
		{"ingest logs, 100 per request", 16, uploads(logsSender{}, 1500, 100, 1000, p.Token)},
		{"ingest spans, 100 per request", 16, uploads(spansSender{}, 1500, 100, 2000, p.Token)},
		{"ingest metrics, 100 per request", 16, uploads(metricsSender{}, 1500, 100, 3000, p.Token)},
		{"ingest logs, 4096 per request", 4, uploads(logsSender{}, 40, 4096, 4000, p.Token)},
	}
}

// mixed is a dashboard in use next to an application that reports: three uploads, then the project list or the latest logs.
func mixed(reads, uploads []workload) []*request {
	out := make([]*request, 0, 1000)
	for i := range 250 {
		out = append(out, uploads[0].pool[i], uploads[1].pool[i], uploads[2].pool[i], reads[i%2].pool[0])
	}
	return out
}
