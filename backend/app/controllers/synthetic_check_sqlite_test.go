//go:build !transactional_pg && !telemetry_ch && !telemetry_duckdb

package controllers

import (
	"encoding/json"
	"net/http"
	"strings"
	"testing"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
)

func TestHTTPMonitorHostValidation(t *testing.T) {
	f := setupAgentFixture(t)
	token := signTestJWT(t, f.userId, "", "", 7*24*time.Hour)
	query := "?projectId=" + f.project.Id.String()
	const path = "/api/synthetics/checks"
	const invalid = `{"url":"http://192.0.2.10/","headers":{"Host":"bad host"}}`
	body := map[string]any{
		"name": "Shop", "checkType": "http", "enabled": true, "config": json.RawMessage(invalid),
		"intervalSeconds": 60, "timeoutSeconds": 5, "failureThreshold": 1,
	}
	send := func(method, route string, want int) models.SyntheticCheck {
		t.Helper()
		rec := f.do(t, token, method, route+query, body)
		if rec.Code != want || (want == 422 && !strings.Contains(rec.Body.String(), "Host")) {
			t.Fatalf("%s %s = %d %s, want %d", method, route, rec.Code, rec.Body.String(), want)
		}
		var check models.SyntheticCheck
		if err := json.Unmarshal(rec.Body.Bytes(), &check); err != nil {
			t.Fatal(err)
		}
		return check
	}
	send(http.MethodPost, path, 422)
	body["config"] = json.RawMessage(`{"url":"http://192.0.2.10/","headers":{"Host":"shop.example"}}`)
	check := send(http.MethodPost, path, 201)
	edit := path + "/" + itoa(check.Id)
	body["config"] = json.RawMessage(invalid)
	send(http.MethodPut, edit, 422)
	body["enabled"] = false
	send(http.MethodPut, edit, 422)

	// Older monitors can have an invalid Host. Settings-only updates omit config.
	if _, err := db.DB.Exec("UPDATE synthetic_checks SET config = ? WHERE id = ?", invalid, check.Id); err != nil {
		t.Fatal(err)
	}
	delete(body, "config")
	delete(body, "enabled")
	body["intervalSeconds"] = 120
	updated := send(http.MethodPut, edit, 200)
	if !updated.Enabled || updated.IntervalSeconds != 120 || string(updated.Config) != invalid {
		t.Fatal("settings update did not preserve the saved probe")
	}
	body["enabled"] = false
	body["config"] = json.RawMessage(invalid)
	if send(http.MethodPut, edit, 200).Enabled {
		t.Fatal("monitor is still enabled")
	}
	delete(body, "config")
	body["timeoutSeconds"] = 10
	updated = send(http.MethodPut, edit, 200)
	if updated.Enabled || updated.TimeoutSeconds != 10 || string(updated.Config) != invalid {
		t.Fatal("settings update did not preserve the paused probe")
	}
	body["enabled"] = true
	send(http.MethodPut, edit, 422)
	body["config"] = check.Config
	if !send(http.MethodPut, edit, 200).Enabled {
		t.Fatal("could not resume the repaired monitor")
	}
}
