//go:build !transactional_pg && !telemetry_ch && !telemetry_duckdb

package controllers

import (
	"database/sql"
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
)

func TestOnlyAChangedConditionResetsTheCooldown(t *testing.T) {
	rule, _ := seedEscalationRule(t, "no_data", `{"dataType":"any","silenceMinutes":10}`, nil, func(tx *sql.Tx, rule *models.NotificationRule) error {
		_, _, err := transactional.NotificationRuleCooldownRepository.Claim(tx, rule.Id, "", time.Hour, time.Now().UTC())
		return err
	})
	gin.SetMode(gin.TestMode)
	router := gin.New()
	router.PUT("/rules/:id", func(c *gin.Context) { c.Set(middleware.ProjectIdContextKey, rule.ProjectId) }, middleware.Transactional, NotificationRuleController.Update)

	for _, step := range []struct {
		name, body string
		cooling    bool
	}{
		{"rename", `"name":"renamed","config":{"dataType":"any","silenceMinutes":10}`, true},
		{"new condition", `"name":"renamed","config":{"dataType":"any","silenceMinutes":20}`, false},
	} {
		body := `{"channelId":` + strconv.Itoa(rule.ChannelId) + `,"ruleType":"no_data","cooldownMinutes":60,` + step.body + `}`
		request := httptest.NewRequest(http.MethodPut, "/rules/"+strconv.Itoa(rule.Id), strings.NewReader(body))
		request.Header.Set("Content-Type", "application/json")
		recorder := httptest.NewRecorder()
		router.ServeHTTP(recorder, request)
		if recorder.Code != http.StatusOK {
			t.Fatalf("%s: %d %s", step.name, recorder.Code, recorder.Body)
		}
		cooldown, err := db.ExecuteTransaction(func(tx *sql.Tx) (*models.NotificationRuleCooldown, error) {
			return transactional.NotificationRuleCooldownRepository.FindForRule(tx, rule.Id)
		})
		if err != nil {
			t.Fatal(err)
		}
		if got := cooldown.CoolingDown(time.Hour, time.Now()); got != step.cooling {
			t.Errorf("%s: cooling down = %v, want %v", step.name, got, step.cooling)
		}
	}
}
