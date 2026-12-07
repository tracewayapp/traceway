//go:build transactional_pg

package cmd

import (
	"strings"
	"sync"
	"testing"

	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/dbtest"
)

func TestBootstrapFileIsAppliedOnceByReplicasStartingTogether(t *testing.T) {
	dbtest.SetupPostgres(t, "../app/migrations/pg")
	longest := strings.Repeat("t", 64)
	path := writeBootstrapFile(t, `
organization: {name: Plant 7, timezone: Europe/Zurich}
users:
  - {email: admin@plant7.example, role: owner, password: correct-horse-battery}
  - {email: viewer@plant7.example, role: readonly, password: correct-horse-battery}
projects:
  - {name: Line Controllers, token: `+longest+`}
  - {name: HMI Panels, framework: react, token: plant7-hmi-panels-ingest, sourceMapToken: `+strings.Repeat("s", 64)+`}
`)

	const replicas = 4
	applied := make([]bool, replicas)
	errs := make([]error, replicas)
	var wg sync.WaitGroup
	for i := range replicas {
		wg.Add(1)
		go func() {
			defer wg.Done()
			applied[i], errs[i] = applyBootstrapFile(path)
		}()
	}
	wg.Wait()

	winners := 0
	for i := range replicas {
		if errs[i] != nil {
			t.Fatalf("replica %d: %v", i, errs[i])
		}
		if applied[i] {
			winners++
		}
	}
	if winners != 1 {
		t.Fatalf("%d replicas applied the file, want exactly 1", winners)
	}

	for table, want := range map[string]int{"organizations": 1, "users": 2, "organization_users": 2, "projects": 2} {
		var count int
		if err := db.DB.QueryRow("SELECT COUNT(*) FROM " + table).Scan(&count); err != nil {
			t.Fatal(err)
		}
		if count != want {
			t.Errorf("%d rows in %s, want %d", count, table, want)
		}
	}
	var token string
	if err := db.DB.QueryRow("SELECT token FROM projects WHERE name = 'Line Controllers'").Scan(&token); err != nil {
		t.Fatal(err)
	}
	if token != longest {
		t.Errorf("the longest allowed token was stored as %q", token)
	}
}
