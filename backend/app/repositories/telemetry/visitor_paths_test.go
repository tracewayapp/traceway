package telemetry

import (
	"context"
	"fmt"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
)

func TestVisitorPaths(t *testing.T) {
	setupTestDB(t)
	ctx := context.Background()
	project := uuid.New()
	from := time.Now().UTC().Truncate(time.Second).Add(-time.Hour)
	to := from.Add(30 * time.Minute)
	tabA, tabB, tabC := uuid.NewString(), uuid.NewString(), uuid.NewString()
	carryOver, earlierStart, comesBack := uuid.NewString(), uuid.NewString(), uuid.NewString()

	var logs []models.LogRecord
	add := func(projectId uuid.UUID, session, event, route string, at time.Time) {
		row := sessionLog(projectId, session, event, "", at)
		row.LogAttributes["http.route"] = route
		row.LogAttributes["user.id"] = "same-visitor"
		logs = append(logs, row)
	}
	page := func(session, route string, seconds int) {
		add(project, session, "page_view", route, from.Add(time.Duration(seconds)*time.Second))
	}
	// Insert out of order and interleave two tabs belonging to the same visitor.
	page(tabA, "/catalog", 12)
	page(tabB, "/search", 13)
	page(tabA, "/", 0)
	page(tabB, "/", 1)
	page(tabA, "/item/:id", 17)
	page(tabA, "/catalog", 21)
	page(tabA, "/checkout", 24)
	page(tabA, "/thanks", 28)
	add(project, tabA, "session.end", "", from.Add(time.Minute))
	add(project, tabB, "session.end", "", from.Add(time.Minute))

	page(tabC, "/", 0)
	page(tabC, "/catalog", 13)
	page(tabC, "/item/:id", 14)
	page(tabC, "/checkout", 22)
	add(project, tabC, "session.end", "", to)

	page(carryOver, "/prior", -1)
	page(carryOver, "/in-range", 10)
	add(project, earlierStart, "session.start", "", from.Add(-time.Hour))
	page(earlierStart, "/in-range", 25)

	page(comesBack, "/campaign", 2)
	add(project, comesBack, "session.end", "", from.Add(3*time.Second))
	page(comesBack, "/offer", 4)

	add(project, uuid.NewString(), "page_view", "/after", to)
	add(project, "", "page_view", "/missing-session", from)
	add(project, uuid.NewString(), "page_view", "", from)
	add(project, tabA, "browser.navigation", "/native-navigation", from)
	add(uuid.New(), tabA, "page_view", "/other-project", from.Add(-time.Second))

	// A conversion after the displayed steps includes the entry path once.
	add(project, tabA, "purchase", "", from.Add(29*time.Second))
	add(project, tabA, "purchase", "", from.Add(30*time.Second))
	add(project, tabB, "purchase", "", from.Add(-time.Second))
	add(project, tabB, "Purchase", "", from.Add(15*time.Second))
	add(project, tabB, "purchase", "", to)
	add(uuid.New(), tabC, "purchase", "", from.Add(25*time.Second))
	add(project, carryOver, "purchase", "", from.Add(15*time.Second))
	add(project, uuid.NewString(), "purchase", "", from)

	if err := LogRecordRepository.InsertAsync(ctx, logs); err != nil {
		t.Fatal(err)
	}
	query := shared.VisitorPathQuery{ProjectId: project, From: from, To: to}
	got, err := LogRecordRepository.VisitorPaths(ctx, query)
	if err != nil {
		t.Fatal(err)
	}
	if got.Sessions != 4 {
		t.Fatalf("got %d sessions, want 4 (%+v)", got.Sessions, got.Nodes)
	}
	want := map[string]int{
		"1:/ → 2:/catalog":          2,
		"1:/ → 2:/search":           1,
		"1:/campaign → 2:/offer":    1,
		"2:/catalog → 3:/item/:id":  2,
		"2:/search → 3:exit":        1,
		"3:/item/:id → 4:/catalog":  1,
		"3:/item/:id → 4:/checkout": 1,
		"4:/catalog → 5:/checkout":  1,
	}
	if len(got.Links) != len(want) {
		t.Fatalf("got %d links, want %d: %+v (%+v)", len(got.Links), len(want), got.Links, got.Nodes)
	}
	for _, link := range got.Links {
		key := visitorPathNodeName(got.Nodes[link.Source]) + " → " + visitorPathNodeName(got.Nodes[link.Target])
		if link.Sessions != want[key] {
			t.Errorf("%s = %d, want %d", key, link.Sessions, want[key])
		}
	}

	query.EventName = "purchase"
	filtered, err := LogRecordRepository.VisitorPaths(ctx, query)
	if err != nil {
		t.Fatal(err)
	}
	wantRoute := []string{"/", "/catalog", "/item/:id", "/catalog", "/checkout"}
	if filtered.Sessions != 1 || len(filtered.Nodes) != len(wantRoute) || len(filtered.Links) != len(wantRoute)-1 {
		t.Fatalf("unexpected purchase paths: %+v", filtered)
	}
	for i, route := range wantRoute {
		node := filtered.Nodes[i]
		if node.Route != route || node.Step != i+1 || node.Sessions != 1 {
			t.Errorf("purchase path step %d = %+v, want %s", i+1, node, route)
		}
	}
	query.EventName = "missing"
	noMatch, err := LogRecordRepository.VisitorPaths(ctx, query)
	if err != nil || noMatch.Sessions != 0 || len(noMatch.Nodes) != 0 || len(noMatch.Links) != 0 {
		t.Fatalf("unknown event = %+v, %v", noMatch, err)
	}

	query.EventName = ""
	query.From, query.To = to.Add(time.Second), to.Add(time.Minute)
	empty, err := LogRecordRepository.VisitorPaths(ctx, query)
	if err != nil || empty.Sessions != 0 || empty.Nodes == nil || empty.Links == nil || len(empty.Nodes)+len(empty.Links) != 0 {
		t.Fatalf("empty period = %+v, %v", empty, err)
	}
}

func TestVisitorPathsGroupsRareRoutesAndPreservesLinks(t *testing.T) {
	setupTestDB(t)
	ctx := context.Background()
	project := uuid.New()
	from := time.Now().UTC().Truncate(time.Second)
	var logs []models.LogRecord
	for i := range 8 {
		session := uuid.NewString()
		for step := range 2 {
			row := sessionLog(project, session, "page_view", "", from.Add(time.Duration(step)*time.Second))
			row.LogAttributes["http.route"] = fmt.Sprintf("/%d-%d", step, i)
			logs = append(logs, row)
		}
	}
	if err := LogRecordRepository.InsertAsync(ctx, logs); err != nil {
		t.Fatal(err)
	}
	got, err := LogRecordRepository.VisitorPaths(ctx, shared.VisitorPathQuery{ProjectId: project, From: from, To: from.Add(time.Minute)})
	if err != nil {
		t.Fatal(err)
	}
	if got.Sessions != 8 || len(got.Nodes) != 14 || len(got.Links) != 7 {
		t.Fatalf("unexpected grouping: %+v", got)
	}
	source, target := got.Nodes[6], got.Nodes[13]
	if source.Kind != "other" || target.Kind != "other" || source.Sessions != 2 || target.Sessions != 2 {
		t.Errorf("unexpected Other nodes: %+v → %+v", source, target)
	}
	if got.Links[6] != (shared.VisitorPathLink{Source: 6, Target: 13, Sessions: 2}) {
		t.Errorf("Other → Other = %+v", got.Links[6])
	}
	var total int
	for _, link := range got.Links {
		total += link.Sessions
	}
	if total != got.Sessions {
		t.Errorf("transition count = %d, want %d", total, got.Sessions)
	}
}

func visitorPathNodeName(node shared.VisitorPathNode) string {
	name := node.Route
	if node.Kind != "route" {
		name = node.Kind
	}
	return fmt.Sprintf("%d:%s", node.Step, name)
}
