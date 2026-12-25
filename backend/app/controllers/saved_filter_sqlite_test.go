//go:build !transactional_pg && !telemetry_ch && !telemetry_duckdb

package controllers

import (
	"database/sql"
	"encoding/json"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"testing"

	"github.com/gin-gonic/gin"
	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/dbtest"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
)

func newSavedFilterFixture(t *testing.T) (*sdkConfigFixture, uuid.UUID) {
	t.Helper()
	dbtest.SetupSQLite(t)
	gin.SetMode(gin.TestMode)
	orgId := createTestOrg(t, "filters-org")
	type seeded struct {
		project, other    *models.Project
		user              *models.User
		otherUser, reader int
	}
	s, err := db.ExecuteTransaction(func(tx *sql.Tx) (seeded, error) {
		project, err := transactional.ProjectRepository.CreateWithOrganization(tx, "plant", "opentelemetry", orgId)
		if err != nil {
			return seeded{}, err
		}
		other, err := transactional.ProjectRepository.CreateWithOrganization(tx, "other", "opentelemetry", orgId)
		if err != nil {
			return seeded{}, err
		}
		user, err := transactional.UserRepository.Create(tx, "ops@example.com", "Ops Engineer", "x")
		if err != nil {
			return seeded{}, err
		}
		if _, err = transactional.OrganizationRepository.AddUser(tx, orgId, user.Id, "user"); err != nil {
			return seeded{}, err
		}
		otherUser := addOrgMember(t, tx, orgId, "other@example.com", "user")
		reader := addOrgMember(t, tx, orgId, "reader@example.com", "readonly")
		return seeded{project: project, other: other, user: user, otherUser: otherUser, reader: reader}, nil
	})
	if err != nil {
		t.Fatalf("seed: %v", err)
	}
	f := &sdkConfigFixture{t: t, router: gin.New(), projectId: s.project.Id}
	scope := func(c *gin.Context) {
		projectId := f.projectId
		if raw := c.Query("projectId"); raw != "" {
			projectId = uuid.MustParse(raw)
		}
		c.Set(middleware.ProjectIdContextKey, projectId)
		userId := s.user.Id
		switch c.Query("as") {
		case "reader":
			userId = s.reader
		case "other":
			userId = s.otherUser
		}
		c.Set(middleware.UserIdContextKey, userId)
	}
	api := f.router.Group("/api", scope, middleware.Transactional)
	api.GET("/saved-filters", SavedFilterController.List)
	api.POST("/saved-filters", SavedFilterController.Create)
	api.PUT("/saved-filters/:id", SavedFilterController.Update)
	api.DELETE("/saved-filters/:id", SavedFilterController.Delete)
	return f, s.other.Id
}

func TestSavedFilterOrder(t *testing.T) {
	for _, page := range []string{"logs", "spans"} {
		got, err := canonicalSavedFilterQuery(page, "service=api&attr=log.region%3Deu&filterOrder=attr0%2Cservice")
		if err != nil || got != "attr=log.region%3Deu&filterOrder=attr0%2Cservice&service=api" {
			t.Errorf("%s lost chip order: %q, %v", page, got, err)
		}
		if _, err := canonicalSavedFilterQuery(page, "filterOrder=attr0%2Cservice"); err == nil {
			t.Errorf("%s accepted an order without filters", page)
		}
	}
}

func TestSavedFiltersLifecycle(t *testing.T) {
	f, otherProject := newSavedFilterFixture(t)

	query := url.Values{
		"projectId": {f.projectId.String()},
		"preset":    {"24h"},
		"attr":      {"log.NodeId=7", "resource.service.name!=simulator"},
		"chart":     {"log.TimerSend"},
		"unknown":   {"dropped"},
	}.Encode()
	code, created := f.do("POST", "/api/saved-filters", `{"page":"logs","name":"  Node 7 timers ","query":`+strconv.Quote(query)+`}`)
	if code != http.StatusCreated {
		t.Fatalf("create = %d %v", code, created)
	}
	if created["name"] != "Node 7 timers" {
		t.Errorf("name = %q, want it trimmed", created["name"])
	}
	stored := created["query"].(string)
	if strings.Contains(stored, "projectId") || strings.Contains(stored, "unknown") {
		t.Errorf("stored query %q keeps params the page does not own", stored)
	}
	if want := "attr=log.NodeId%3D7&attr=resource.service.name%21%3Dsimulator&chart=log.TimerSend&preset=24h"; stored != want {
		t.Errorf("stored query = %q, want %q (sorted keys, attr order kept)", stored, want)
	}
	id := int(created["id"].(float64))

	for name, body := range map[string]string{
		"duplicate name, other case": `{"page":"logs","name":"node 7 TIMERS","query":"preset=1h"}`,
		"no name":                    `{"page":"logs","name":"  ","query":"preset=1h"}`,
		"long name":                  `{"page":"logs","name":"` + strings.Repeat("n", 101) + `","query":"preset=1h"}`,
		"unknown page":               `{"page":"not-a-page","name":"x","query":"preset=1h"}`,
		"nothing to save":            `{"page":"logs","name":"x","query":"projectId=abc&other=1"}`,
		"bad query":                  `{"page":"logs","name":"x","query":"attr=%zz"}`,
		"too long":                   `{"page":"logs","name":"x","query":"search=` + strings.Repeat("a", 9000) + `"}`,
	} {
		if code, out := f.do("POST", "/api/saved-filters", body); code != http.StatusUnprocessableEntity {
			t.Errorf("%s: got %d %v, want 422", name, code, out)
		}
	}

	if code, out := f.do("POST", "/api/saved-filters", `{"page":"logs","name":"Errors","query":"?minSeverity=17"}`); code != http.StatusCreated {
		t.Fatalf("second create = %d %v", code, out)
	}

	code, listed := f.do("GET", "/api/saved-filters?page=logs", "")
	if code != http.StatusOK {
		t.Fatalf("list = %d %v", code, listed)
	}
	items := listed["data"].([]any)
	if len(items) != 2 || items[0].(map[string]any)["name"] != "Errors" || items[1].(map[string]any)["name"] != "Node 7 timers" {
		t.Fatalf("list = %v, want both filters by name", items)
	}
	if items[1].(map[string]any)["createdByName"] != "Ops Engineer" {
		t.Errorf("createdByName = %v, want the author", items[1].(map[string]any)["createdByName"])
	}
	if code, out := f.do("GET", "/api/saved-filters?page=nope", ""); code != http.StatusBadRequest {
		t.Errorf("list of an unknown page = %d %v, want 400", code, out)
	}
	if code, out := f.do("GET", "/api/saved-filters?page=logs&projectId="+otherProject.String(), ""); code != http.StatusOK || len(out["data"].([]any)) != 0 {
		t.Errorf("another project sees %v, want nothing", out)
	}

	path := "/api/saved-filters/" + strconv.Itoa(id)
	if code, out := f.do("PUT", path, `{"name":"errors"}`); code != http.StatusUnprocessableEntity {
		t.Errorf("rename onto another filter's name = %d %v, want 422", code, out)
	}
	code, updated := f.do("PUT", path, `{"name":"Node 7 slow timers","query":"preset=6h&attr=log.NodeId%3D7"}`)
	if code != http.StatusOK || updated["name"] != "Node 7 slow timers" || updated["query"] != "attr=log.NodeId%3D7&preset=6h" {
		t.Fatalf("update = %d %v", code, updated)
	}
	if code, out := f.do("PUT", path, `{"name":"node 7 SLOW timers"}`); code != http.StatusOK {
		t.Errorf("changing only the case of its own name = %d %v, want 200", code, out)
	}
	if code, out := f.do("PUT", path+"?projectId="+otherProject.String(), `{"name":"stolen"}`); code != http.StatusNotFound {
		t.Errorf("update from another project = %d %v, want 404", code, out)
	}
	if code, out := f.do("DELETE", path+"?projectId="+otherProject.String(), ""); code != http.StatusNotFound {
		t.Errorf("delete from another project = %d %v, want 404", code, out)
	}
	if code, out := f.do("DELETE", path, ""); code != http.StatusOK {
		t.Fatalf("delete = %d %v", code, out)
	}
	if code, out := f.do("DELETE", path, ""); code != http.StatusNotFound {
		t.Errorf("second delete = %d %v, want 404", code, out)
	}
	if code, out := f.do("GET", "/api/saved-filters?page=logs", ""); code != http.StatusOK || len(out["data"].([]any)) != 1 {
		t.Errorf("after delete the list = %v, want one filter", out)
	}

	// The spans page keeps its own params and its own names: a logs param is dropped, and a name used on logs is free.
	spansQuery := "preset=60m&service=checkout-api&minMs=40&attr=db.system%3Dpostgresql&attr=cache.hit!%3F%3D&chart=duration&search=x"
	code, spans := f.do("POST", "/api/saved-filters", `{"page":"spans","name":"Errors","query":`+strconv.Quote(spansQuery)+`}`)
	if code != http.StatusCreated {
		t.Fatalf("create on spans = %d %v", code, spans)
	}
	if got, want := spans["query"], "attr=db.system%3Dpostgresql&attr=cache.hit%21%3F%3D&chart=duration&minMs=40&preset=60m&service=checkout-api"; got != want {
		t.Errorf("spans query = %q, want %q", got, want)
	}
	if code, out := f.do("GET", "/api/saved-filters?page=spans", ""); code != http.StatusOK || len(out["data"].([]any)) != 1 {
		t.Errorf("spans list = %d %v, want its one filter", code, out)
	}
	if code, out := f.do("GET", "/api/saved-filters?page=logs", ""); code != http.StatusOK || len(out["data"].([]any)) != 1 {
		t.Errorf("logs list after a spans save = %v, want its one filter", out)
	}
}

func TestSavedFilterVisibility(t *testing.T) {
	f, otherProject := newSavedFilterFixture(t)
	const endpoint = "/api/saved-filters"
	call := func(want int, method, path, body string) map[string]any {
		t.Helper()
		code, out := f.do(method, endpoint+path, body)
		if code != want {
			t.Fatalf("%s %q = %d %v, want %d", method, path, code, out, want)
		}
		return out
	}
	const legacy = `{"page":"logs","name":"Errors","query":"minSeverity=17"}`
	const private = `{"page":"logs","visibility":"personal","ownerId":12345,"name":"Errors","query":"service=private"}`
	shared := call(201, "POST", "", legacy)
	if shared["ownerId"] != nil {
		t.Fatal("legacy request must create a shared filter")
	}
	idPath := func(row map[string]any) string { return "/" + strconv.Itoa(int(row["id"].(float64))) }
	own := call(201, "POST", "", private)
	if own["ownerId"] != own["createdBy"] || own["ownerId"] == nil {
		t.Fatalf("incorrect owner %v", own)
	}
	call(422, "POST", "", private)
	call(422, "POST", "", strings.Replace(private, "personal", "public", 1))
	call(422, "PUT", idPath(own), `{"visibility":"shared"}`)
	for _, other := range []string{"other", "reader"} {
		list := call(200, "GET", "?page=logs&as="+other, "")["data"].([]any)
		if len(list) != 1 || list[0].(map[string]any)["id"] != shared["id"] {
			t.Fatalf("leaked private filter: %v", list)
		}
		call(404, "PUT", idPath(own)+"?as="+other, `{"name":"exposed"}`)
		call(404, "DELETE", idPath(own)+"?as="+other, "")
		theirs := call(201, "POST", "?as="+other, private)
		call(200, "PUT", idPath(theirs)+"?as="+other, `{"name":"My view","query":"service=other"}`)
		call(200, "DELETE", idPath(theirs)+"?as="+other, "")
	}
	call(403, "POST", "?as=reader", legacy)
	call(403, "PUT", idPath(shared)+"?as=reader", `{"name":"changed"}`)
	call(403, "DELETE", idPath(shared)+"?as=reader", "")
	call(404, "DELETE", idPath(own)+"?projectId="+otherProject.String(), "")
	call(200, "PUT", idPath(shared)+"?as=other", `{"name":"Team"}`)
	call(200, "PUT", idPath(own), `{"name":"Team"}`)
	if rows := call(200, "GET", "?page=logs", "")["data"].([]any); len(rows) != 2 {
		t.Fatalf("expected both groups: %v", rows)
	}
	call(200, "DELETE", idPath(shared)+"?as=other", "")
}

func TestSavedFilterProjectPages(t *testing.T) {
	f, _ := newSavedFilterFixture(t)
	for page, fields := range savedChipPages {
		values := url.Values{"projectId": {"other"}, "preset": {"1h"}}
		for _, field := range fields {
			chip := savedChip{Kind: "field", Key: field, Value: "abc"}
			switch field {
			case "text":
				chip.Kind = "text"
			case "@":
				chip.Kind = "attr"
				chip.Key = "client.id"
				chip.Op = "!="
			}
			data, err := json.Marshal(chip)
			if err != nil {
				t.Fatal(err)
			}
			values.Add("chip", string(data))
		}
		body := `{"visibility":"personal","name":"Test","page":"` + page + `","query":` + strconv.Quote(values.Encode()) + `}`
		code, out := f.do("POST", "/api/saved-filters", body)
		want := url.Values{"chip": values["chip"]}.Encode()
		if code != 201 || out["query"] != want {
			t.Fatalf("%s: %d %v, want %s", page, code, out, want)
		}
		code, out = f.do("GET", "/api/saved-filters?page="+page, "")
		if code != 200 || len(out["data"].([]any)) != 1 {
			t.Fatalf("%s: %d %v", page, code, out)
		}
	}
	for _, raw := range []string{"", "null", `{"kind":"text","key":"text","value":"x"}`, `{"kind":"field","key":"projectId","value":"x"}`, `{"kind":"attr","key":"x","op":"bad","value":"y"}`} {
		if _, err := canonicalSavedFilterQuery("visitor-paths", "chip="+url.QueryEscape(raw)); err == nil {
			t.Errorf("accepted %q", raw)
		}
	}
}
