//go:build transactional_pg

package companion

import (
	"bytes"
	"database/sql"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"sync"
	"sync/atomic"
	"testing"

	"github.com/gin-gonic/gin"
	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/config"
	"github.com/tracewayapp/traceway/backend/v2/app/controllers"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/dbtest"
	"github.com/tracewayapp/traceway/backend/v2/app/hooks"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
)

func setup(t *testing.T) (http.Handler, *models.Organization, *models.User) {
	t.Helper()
	gin.SetMode(gin.TestMode)
	dbtest.SetupPostgres(t, "../migrations/pg")
	config.Config.JWTSecret = "a secret of the companion tests, long enough"
	project, member, check, organization := controllers.ProjectLimitHook, controllers.MemberLimitHook, controllers.CheckLimitHook, controllers.OrganizationLimitHook
	created, requested := controllers.PostRegistrationHooks, controllers.PostRegistrationRequestHooks
	t.Cleanup(func() {
		controllers.ProjectLimitHook, controllers.MemberLimitHook, controllers.CheckLimitHook, controllers.OrganizationLimitHook = project, member, check, organization
		controllers.PostRegistrationHooks, controllers.PostRegistrationRequestHooks = created, requested
	})
	var user *models.User
	org, err := db.ExecuteTransaction(func(tx *sql.Tx) (*models.Organization, error) {
		var err error
		if user, err = transactional.UserRepository.Create(tx, "owner@example.com", "Owner", "hash"); err != nil {
			return nil, err
		}
		return transactional.OrganizationRepository.Create(tx, "Org", "UTC")
	})
	if err != nil {
		t.Fatal(err)
	}
	router := gin.New()
	Register(router)
	return router, org, user
}

func call(t *testing.T, router http.Handler, method, path, token string, body any) *httptest.ResponseRecorder {
	t.Helper()
	encoded, err := json.Marshal(body)
	if err != nil {
		t.Fatal(err)
	}
	request := httptest.NewRequest(method, path, bytes.NewReader(encoded))
	request.Header.Set("Authorization", "Bearer "+token)
	response := httptest.NewRecorder()
	router.ServeHTTP(response, request)
	return response
}

func count(t *testing.T, query string, args ...any) int {
	t.Helper()
	var n int
	if err := db.DB.QueryRow(query, args...).Scan(&n); err != nil {
		t.Fatal(err)
	}
	return n
}

func TestInternalRoutesNeedTheSecret(t *testing.T) {
	router, _, _ := setup(t)
	for _, token := range []string{"", config.Config.JWTSecret, Secret() + "0"} {
		for path, method := range map[string]string{"/internal/permissions": "GET", "/internal/limits": "POST", "/internal/reports": "POST"} {
			if got := call(t, router, method, path, token, gin.H{}).Code; got != http.StatusUnauthorized {
				t.Errorf("%s with %q answered %d", path, token, got)
			}
		}
	}
}

func TestLimitSeesPendingProjectsAndKeepsNothing(t *testing.T) {
	router, org, _ := setup(t)
	controllers.ProjectLimitHook = func(tx *sql.Tx, id int) error {
		projects, err := transactional.ProjectRepository.FindByOrganizationId(tx, id)
		if err != nil {
			return err
		}
		if len(projects) >= 2 {
			return &controllers.LimitExceededError{Message: "two projects at most"}
		}
		return nil
	}
	for pending, want := range []string{"", "", "two projects at most"} {
		response := call(t, router, "POST", "/internal/limits", Secret(), gin.H{"kind": "project", "id": org.Id, "pending": pending})
		var answer struct{ Message string }
		if err := json.Unmarshal(response.Body.Bytes(), &answer); err != nil || response.Code != 200 || answer.Message != want {
			t.Errorf("%d pending: %d %s, want %q", pending, response.Code, response.Body, want)
		}
	}
	if n := count(t, "SELECT count(*) FROM projects"); n != 0 {
		t.Errorf("%d placeholder projects were kept", n)
	}

	controllers.MemberLimitHook = func(*sql.Tx, int) error { return errors.New("database is gone") }
	if got := call(t, router, "POST", "/internal/limits", Secret(), gin.H{"kind": "member", "id": org.Id}).Code; got != 500 {
		t.Errorf("a failing hook answered %d, want 500", got)
	}
	if got := call(t, router, "POST", "/internal/limits", Secret(), gin.H{"kind": "check", "id": org.Id}); got.Code != 200 || got.Body.String() != `{"message":""}` {
		t.Errorf("no hook answered %d %s", got.Code, got.Body)
	}
	if got := call(t, router, "POST", "/internal/limits", Secret(), gin.H{"kind": "other", "id": org.Id}).Code; got != 400 {
		t.Errorf("an unknown limit answered %d, want 400", got)
	}
}

func TestReportsReachTheHooks(t *testing.T) {
	router, org, _ := setup(t)
	project := uuid.New()
	var seen []hooks.ReportEvent
	hooks.RegisterReportHook(func(event hooks.ReportEvent) {
		if event.ProjectId != project {
			return
		}
		seen = append(seen, event)
		if event.ErrorCount == 1 {
			panic("a hook that fails")
		}
	})
	body := `{"id":"` + uuid.NewString() + `","reports":[
		{"OrganizationId":` + jsonInt(org.Id) + `,"ProjectId":"` + project.String() + `","ErrorCount":1},
		{"OrganizationId":` + jsonInt(org.Id) + `,"ProjectId":"` + project.String() + `","EndpointCount":3,"ErrorCount":2,"TelemetryBytes":512,"ExceptionHashes":["abc"],
		 "Exceptions":[{"projectId":"` + project.String() + `","exceptionHash":"abc","stackTrace":"boom","isMessage":false,"appVersion":"1.2"}]}]}`
	for range 2 {
		response := call(t, router, "POST", "/internal/reports", Secret(), json.RawMessage(body))
		if response.Code != http.StatusNoContent {
			t.Fatalf("answered %d %s", response.Code, response.Body)
		}
	}
	if len(seen) != 2 {
		t.Fatalf("the hook saw %d events of a batch sent twice, want 2", len(seen))
	}
	got := seen[1]
	if got.OrganizationId != org.Id || got.EndpointCount != 3 || got.ErrorCount != 2 || got.TelemetryBytes != 512 || len(got.Exceptions) != 1 ||
		got.Exceptions[0].ExceptionHash != "abc" || got.Exceptions[0].StackTrace != "boom" || got.Exceptions[0].AppVersion != "1.2" {
		t.Errorf("the hook saw %+v", got)
	}
}

func jsonInt(n int) string {
	encoded, _ := json.Marshal(n)
	return string(encoded)
}

func addEvent(t *testing.T, kind string, payload any) {
	t.Helper()
	encoded, err := json.Marshal(payload)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := db.DB.Exec("INSERT INTO extension_events (kind, payload) VALUES ($1, $2)", kind, encoded); err != nil {
		t.Fatal(err)
	}
}

func TestEventsRunOnceAcrossInstances(t *testing.T) {
	_, org, user := setup(t)
	var ran atomic.Int32
	var cookie atomic.Value
	controllers.PostRegistrationHooks = []func(*sql.Tx, *models.Organization, *models.User) error{func(tx *sql.Tx, o *models.Organization, u *models.User) error {
		if o.Id != org.Id || o.Name != "Org" || u.Id != user.Id {
			t.Errorf("the hook got organization %+v and user %+v", o, u)
		}
		ran.Add(1)
		return nil
	}}
	controllers.PostRegistrationRequestHooks = []func(*gin.Context, *sql.Tx, *models.Organization, *models.User) error{func(c *gin.Context, _ *sql.Tx, _ *models.Organization, _ *models.User) error {
		value, _ := c.Cookie("tw_ref")
		cookie.Store(value)
		c.SetCookie("tw_ref", "", -1, "/", "", true, true)
		return nil
	}}
	for range 20 {
		addEvent(t, organizationCreated, createdOrganization{OrganizationId: org.Id, UserId: user.Id, Cookie: "a=b; tw_ref=friend"})
	}
	addEvent(t, organizationCreated, createdOrganization{OrganizationId: org.Id + 1000, UserId: user.Id})
	var instances sync.WaitGroup
	for range 4 {
		instances.Go(func() { RunDueEvents(t.Context()) })
	}
	instances.Wait()
	if ran.Load() != 20 || cookie.Load() != "friend" {
		t.Errorf("hooks ran %d times with cookie %v, want 20 and friend", ran.Load(), cookie.Load())
	}
	if n := count(t, "SELECT count(*) FROM extension_events"); n != 0 {
		t.Errorf("%d events are left", n)
	}
}

func TestFailedEventIsRolledBackAndRetriedWithoutHoldingUpOthers(t *testing.T) {
	_, org, user := setup(t)
	project := uuid.New()
	fail, created := true, 0
	controllers.PostRegistrationHooks = []func(*sql.Tx, *models.Organization, *models.User) error{func(tx *sql.Tx, _ *models.Organization, _ *models.User) error {
		if _, err := tx.Exec("UPDATE organizations SET name = 'provisioned'"); err != nil {
			return err
		}
		if fail {
			panic("not yet")
		}
		created++
		return nil
	}}
	var delivered []string
	hooks.RegisterAlertHook(func(tx *sql.Tx, alert hooks.Alert) error {
		if alert.ProjectID != project {
			return nil
		}
		delivered = append(delivered, alert.DeliveryID)
		if alert.DeliveryID == "delivery-1" {
			_, err := tx.Exec("SELECT nothing FROM nowhere")
			return err
		}
		return nil
	})
	addEvent(t, organizationCreated, createdOrganization{OrganizationId: org.Id, UserId: user.Id})
	addEvent(t, "from.the.future", gin.H{})
	// As in Go's own dispatch, an alert hook that fails is reported and skipped.
	addEvent(t, alertFired, hooks.Alert{ProjectID: project, DeliveryID: "delivery-1"})
	addEvent(t, alertFired, hooks.Alert{ProjectID: project, DeliveryID: "delivery-2"})
	if tried := RunDueEvents(t.Context()); tried != 4 {
		t.Errorf("tried %d events, want 4", tried)
	}
	if len(delivered) != 2 || delivered[1] != "delivery-2" {
		t.Errorf("delivered %v, want both", delivered)
	}
	if n := count(t, "SELECT count(*) FROM organizations WHERE name = 'provisioned'"); n != 0 {
		t.Error("the write of a failed hook was kept")
	}
	if n := count(t, "SELECT count(*) FROM extension_events WHERE attempts = 1 AND last_error <> '' AND next_attempt_at > created_at"); n != 2 {
		t.Errorf("%d events wait for another try, want 2", n)
	}
	fail = false
	if _, err := db.DB.Exec("UPDATE extension_events SET next_attempt_at = now(), attempts = 40"); err != nil {
		t.Fatal(err)
	}
	RunDueEvents(t.Context())
	if created != 1 || count(t, "SELECT count(*) FROM organizations WHERE name = 'provisioned'") != 1 {
		t.Errorf("the hook ran %d times after its retry was due, want 1", created)
	}
	if n := count(t, "SELECT count(*) FROM extension_events WHERE kind = 'from.the.future' AND next_attempt_at BETWEEN now() + interval '59 minutes' AND now() + interval '1 hour'"); n != 1 {
		t.Error("an event that keeps failing does not wait an hour")
	}
	if tried := RunDueEvents(t.Context()); tried != 0 {
		t.Errorf("tried %d events before they were due", tried)
	}
}
