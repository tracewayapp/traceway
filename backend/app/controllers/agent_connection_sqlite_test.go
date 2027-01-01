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
	"github.com/tracewayapp/traceway/backend/v2/app/services"
	"github.com/tracewayapp/traceway/backend/v2/app/services/authserver"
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

func TestAgentConnections_removeCutsAccessAtOnce(t *testing.T) {
	f := setupAgentFixture(t)
	login := func(userId int, clientId string) string {
		t.Helper()
		tokens, err := db.ExecuteTransaction(func(tx *sql.Tx) (*models.TokenSetResponse, error) {
			return authserver.IssueTokenSet(tx, userId, "agent@example.com", clientId, models.ScopeRead)
		})
		if err != nil {
			t.Fatalf("sign in %s: %v", clientId, err)
		}
		return tokens.AccessToken
	}
	// Two logins of the same client, as one agent on two computers has.
	laptop := login(f.userId, "dcr-claude")
	desktop := login(f.userId, "dcr-claude")
	login(f.userId+1000, "dcr-other")

	family := func(accessToken string) string {
		t.Helper()
		claims, err := services.ValidateToken(accessToken)
		if err != nil || claims.FamilyId == "" {
			t.Fatalf("access token names no family: %+v, %v", claims, err)
		}
		return claims.FamilyId
	}
	others, err := transactional.RefreshTokenRepository.ListActiveByUser(db.DB, f.userId+1000, time.Now())
	if err != nil || len(others) != 1 {
		t.Fatalf("other user's connections: %v, %v", others, err)
	}

	session := signTestJWT(t, f.userId, "", "", 7*24*time.Hour)
	read := func(token string) int { return f.do(t, token, http.MethodGet, "/api/projects", nil).Code }
	remove := func(token, id string) int {
		return f.do(t, token, http.MethodDelete, "/api/me/agent-connections/"+id, nil).Code
	}
	laptopFamily := family(laptop)

	if got := read(laptop); got != http.StatusOK {
		t.Fatalf("agent before removal: %d", got)
	}
	if got := remove(laptop, laptopFamily); got != http.StatusForbidden {
		t.Errorf("an agent removing a connection got %d, want 403", got)
	}
	if got := remove(session, others[0].Id); got != http.StatusNotFound {
		t.Errorf("removing another user's connection got %d, want 404", got)
	}
	if got := remove(session, laptopFamily); got != http.StatusOK {
		t.Fatalf("remove: %d", got)
	}
	if got := read(laptop); got != http.StatusUnauthorized {
		t.Errorf("the removed agent's access token still got %d, want 401", got)
	}
	if got := read(desktop); got != http.StatusOK {
		t.Errorf("the same agent on another computer got %d, want 200", got)
	}
	if got := read(session); got != http.StatusOK {
		t.Errorf("the dashboard session got %d, want 200", got)
	}
	if got := remove(session, laptopFamily); got != http.StatusNotFound {
		t.Errorf("removing it again got %d, want 404", got)
	}

	if _, err := transactional.RefreshTokenRepository.PruneExpired(db.DB, time.Now()); err != nil {
		t.Fatalf("prune: %v", err)
	}
	if got := read(laptop); got != http.StatusUnauthorized {
		t.Errorf("after the revoked rows were pruned the access token got %d, want 401", got)
	}
}

func TestAgentConnections_accessSurvivesARefresh(t *testing.T) {
	f := setupAgentFixture(t)
	first, err := db.ExecuteTransaction(func(tx *sql.Tx) (*models.TokenSetResponse, error) {
		return authserver.IssueTokenSet(tx, f.userId, "agent@example.com", "dcr-claude", models.ScopeRead)
	})
	if err != nil {
		t.Fatalf("sign in: %v", err)
	}
	second, err := authserver.RotateRefresh(t.Context(), first.RefreshToken)
	if err != nil {
		t.Fatalf("refresh: %v", err)
	}
	for name, token := range map[string]string{"old": first.AccessToken, "new": second.AccessToken} {
		if got := f.do(t, token, http.MethodGet, "/api/projects", nil).Code; got != http.StatusOK {
			t.Errorf("the %s access token got %d after a refresh, want 200", name, got)
		}
	}
}
