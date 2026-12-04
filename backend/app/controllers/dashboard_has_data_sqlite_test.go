//go:build !transactional_pg && !telemetry_ch && !telemetry_duckdb

package controllers

import (
	"database/sql"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/dbtest"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
)

func TestDashboardOverviewShowsTheSetupGuideOnlyInAnOrganizationsFirst72Hours(t *testing.T) {
	dbtest.SetupSQLite(t)
	gin.SetMode(gin.TestMode)
	router := gin.New()
	router.GET("/api/dashboard/overview", DashboardController.GetDashboardOverview)

	emptyProject := func(organizationAge time.Duration) uuid.UUID {
		t.Helper()
		organizationId := createTestOrg(t, "org-"+uuid.NewString())
		project, err := db.ExecuteTransaction(func(tx *sql.Tx) (*models.Project, error) {
			if _, err := tx.Exec("UPDATE organizations SET created_at = ? WHERE id = ?", time.Now().UTC().Add(-organizationAge), organizationId); err != nil {
				return nil, err
			}
			return transactional.ProjectRepository.CreateWithOrganization(tx, "api", "opentelemetry", organizationId)
		})
		if err != nil {
			t.Fatalf("seed: %v", err)
		}
		t.Cleanup(func() { projectsPastSetup.Delete(project.Id) })
		return project.Id
	}
	hasData := func(projectId uuid.UUID) bool {
		t.Helper()
		w := httptest.NewRecorder()
		router.ServeHTTP(w, httptest.NewRequest(http.MethodGet, "/api/dashboard/overview?projectId="+projectId.String(), nil))
		if w.Code != http.StatusOK {
			t.Fatalf("status %d: %s", w.Code, w.Body.String())
		}
		var overview DashboardOverviewResponse
		if err := json.Unmarshal(w.Body.Bytes(), &overview); err != nil {
			t.Fatal(err)
		}
		return overview.HasData
	}

	if hasData(emptyProject(71 * time.Hour)) {
		t.Fatal("an empty project of a 71h old organization must get the setup guide")
	}

	// A new project of an old organization: nothing before the project could
	// hold its data, but the guide is tied to the organization's age.
	stubProjectDataCountOnly(t, func() { t.Error("read the history of a project whose organization is 73h old") })
	if !hasData(emptyProject(73 * time.Hour)) {
		t.Fatal("an empty project of a 73h old organization must get its dashboard, not the setup guide")
	}
}
