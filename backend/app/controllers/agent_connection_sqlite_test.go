//go:build !transactional_pg && !telemetry_ch && !telemetry_duckdb

package controllers

import (
	"database/sql"
	"encoding/json"
	"net/http"
	"testing"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
)

func TestAgentConnections_listsLiveFamiliesOfTheCaller(t *testing.T) {
	f := setupAgentFixture(t)
	other, err := db.ExecuteTransaction(func(tx *sql.Tx) (*models.User, error) {
		return transactional.UserRepository.Create(tx, "other@example.com", "Other", "x")
	})
	if err != nil {
		t.Fatalf("create other user: %v", err)
	}
	if err := transactional.OauthClientRepository.Create(db.DB, &models.OauthClient{
		Id: "dcr-claude", Name: "Claude Code", RedirectUris: []string{"http://localhost/callback"}, CreatedAt: time.Now(),
	}); err != nil {
		t.Fatalf("register client: %v", err)
	}

	insert := func(token, family string, userId int, clientId, scope string, expires time.Time) {
		t.Helper()
		if err := transactional.RefreshTokenRepository.Insert(db.DB, token, family, userId, clientId, scope, expires); err != nil {
			t.Fatalf("insert refresh token: %v", err)
		}
	}
	later := time.Now().Add(time.Hour)
	insert("twr_mcp_old", "fam-mcp", f.userId, "dcr-claude", models.ScopeRead, later)
	if _, err := transactional.RefreshTokenRepository.MarkUsedIfUnused(db.DB, "twr_mcp_old", time.Now()); err != nil {
		t.Fatalf("rotate: %v", err)
	}
	insert("twr_mcp_new", "fam-mcp", f.userId, "dcr-claude", models.ScopeRead, later)
	insert("twr_cli", "fam-cli", f.userId, "traceway-cli-write", models.ScopeWrite, later)
	insert("twr_revoked", "fam-revoked", f.userId, "traceway-cli", models.ScopeRead, later)
	if err := transactional.RefreshTokenRepository.RevokeFamily(db.DB, "fam-revoked"); err != nil {
		t.Fatalf("revoke: %v", err)
	}
	insert("twr_expired", "fam-expired", f.userId, "traceway-cli", models.ScopeRead, time.Now().Add(-time.Minute))
	insert("twr_other", "fam-other", other.Id, "traceway-cli", models.ScopeRead, later)

	session := signTestJWT(t, f.userId, "", "", 7*24*time.Hour)
	rec := f.do(t, session, http.MethodGet, "/api/me/agent-connections", nil)
	if rec.Code != http.StatusOK {
		t.Fatalf("status %d: %s", rec.Code, rec.Body.String())
	}
	var got []models.AgentConnection
	if err := json.Unmarshal(rec.Body.Bytes(), &got); err != nil {
		t.Fatalf("decode: %v", err)
	}
	byId := map[string]models.AgentConnection{}
	for _, c := range got {
		byId[c.Id] = c
	}
	if len(got) != 2 || len(byId) != 2 {
		t.Fatalf("want the two live families once each, got %+v", got)
	}
	if c := byId["fam-mcp"]; c.ClientName != "Claude Code" || c.Scope != models.ScopeRead || c.LastActiveAt.IsZero() {
		t.Errorf("MCP family = %+v", c)
	}
	if c := byId["fam-cli"]; c.ClientId != "traceway-cli-write" || c.ClientName != "" || c.Scope != models.ScopeWrite {
		t.Errorf("CLI family = %+v", c)
	}
}

func TestAgentConnections_emptyListIsAnArray(t *testing.T) {
	f := setupAgentFixture(t)
	rec := f.do(t, signTestJWT(t, f.userId, "", "", 7*24*time.Hour), http.MethodGet, "/api/me/agent-connections", nil)
	if rec.Code != http.StatusOK || rec.Body.String() != "[]" {
		t.Fatalf("got %d %s", rec.Code, rec.Body.String())
	}
}

func TestAgentConnections_notReachableWithAgentCredentials(t *testing.T) {
	f := setupAgentFixture(t)
	rec := f.do(t, f.pat(t, models.ScopeRead), http.MethodGet, "/api/me/agent-connections", nil)
	if rec.Code != http.StatusForbidden {
		t.Fatalf("agent credential got %d, want 403", rec.Code)
	}
}
