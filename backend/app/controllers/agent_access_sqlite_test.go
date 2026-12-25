//go:build !transactional_pg && !telemetry_ch && !telemetry_duckdb

package controllers

import (
	"bytes"
	"context"
	"database/sql"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/golang-jwt/jwt/v5"
	"github.com/google/uuid"

	"github.com/tracewayapp/traceway/backend/v2/app/config"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/dbtest"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
	"github.com/tracewayapp/traceway/backend/v2/app/services"
	"github.com/tracewayapp/traceway/backend/v2/app/services/authserver"
)

const agentTestSecret = "agent-access-test-secret-0123456789abcdef"

type agentFixture struct {
	engine       *gin.Engine
	orgId        int
	project      *models.Project
	otherProject *models.Project
	userId       int
}

func setupAgentFixture(t *testing.T) *agentFixture {
	t.Helper()
	gin.SetMode(gin.TestMode)
	dbtest.SetupSQLite(t)
	previous := config.Config.JWTSecret
	config.Config.JWTSecret = agentTestSecret
	t.Cleanup(func() { config.Config.JWTSecret = previous })
	if err := services.InitJWT(); err != nil {
		t.Fatalf("init jwt: %v", err)
	}
	middleware.InitUseAppAuth()
	middleware.InitRequireWriteAccess()
	middleware.InitRequireProjectAccess()
	middleware.InitRequireAdminAccess()
	middleware.InitRequireOrganizationAccess()

	f := &agentFixture{}
	f.orgId = createTestOrg(t, "agent-org")
	otherOrg := createTestOrg(t, "foreign-org")
	var err error
	f.project, err = db.ExecuteTransaction(func(tx *sql.Tx) (*models.Project, error) {
		return transactional.ProjectRepository.CreateWithOrganization(tx, "agent-project", "opentelemetry", f.orgId)
	})
	if err != nil {
		t.Fatalf("create project: %v", err)
	}
	f.otherProject, err = db.ExecuteTransaction(func(tx *sql.Tx) (*models.Project, error) {
		return transactional.ProjectRepository.CreateWithOrganization(tx, "foreign-project", "opentelemetry", otherOrg)
	})
	if err != nil {
		t.Fatalf("create foreign project: %v", err)
	}
	user, err := db.ExecuteTransaction(func(tx *sql.Tx) (*models.User, error) {
		u, err := transactional.UserRepository.Create(tx, "agent@example.com", "Agent Owner", "x")
		if err != nil {
			return nil, err
		}
		_, err = transactional.OrganizationRepository.AddUser(tx, f.orgId, u.Id, "owner")
		return u, err
	})
	if err != nil {
		t.Fatalf("create user: %v", err)
	}
	f.userId = user.Id

	f.engine = gin.New()
	RegisterControllers(f.engine.Group("/api"))
	return f
}

func (f *agentFixture) pat(t *testing.T, scope string) string {
	t.Helper()
	prefix := "twp_"
	if scope == models.ScopeWrite {
		prefix = "tww_"
	}
	token := prefix + uuid.NewString()
	expires := time.Now().Add(time.Hour)
	_, err := db.ExecuteTransaction(func(tx *sql.Tx) (struct{}, error) {
		return struct{}{}, transactional.PersonalAccessTokenRepository.Create(tx, uuid.NewString(), token, token[:12], f.userId, "test "+scope, scope, &expires)
	})
	if err != nil {
		t.Fatalf("create pat: %v", err)
	}
	return token
}

func (f *agentFixture) do(t *testing.T, token, method, path string, body any) *httptest.ResponseRecorder {
	t.Helper()
	var buf bytes.Buffer
	if body != nil {
		_ = json.NewEncoder(&buf).Encode(body)
	}
	req := httptest.NewRequest(method, path, &buf)
	req.Header.Set("Authorization", "Bearer "+token)
	req.Header.Set("Content-Type", "application/json")
	rec := httptest.NewRecorder()
	f.engine.ServeHTTP(rec, req)
	return rec
}

func (f *agentFixture) archivePath(project *models.Project) string {
	return "/api/exception-stack-traces/archive?projectId=" + project.Id.String()
}

func (f *agentFixture) archive(t *testing.T, token string) *httptest.ResponseRecorder {
	t.Helper()
	return f.do(t, token, http.MethodPost, f.archivePath(f.project), map[string]any{"hashes": []string{"abcdef0123456789"}})
}

func (f *agentFixture) setAgentWrites(t *testing.T, enabled bool) {
	t.Helper()
	_, err := db.ExecuteTransaction(func(tx *sql.Tx) (struct{}, error) {
		return struct{}{}, transactional.OrganizationRepository.SetAgentWriteEnabled(tx, f.orgId, enabled)
	})
	if err != nil {
		t.Fatalf("set agent writes: %v", err)
	}
}

func (f *agentFixture) auditEvents(t *testing.T) []*models.AgentWriteEvent {
	t.Helper()
	events, err := db.ExecuteTransaction(func(tx *sql.Tx) ([]*models.AgentWriteEvent, error) {
		events, _, err := transactional.AgentWriteEventRepository.ListByOrganization(tx, f.orgId, 1, 100)
		return events, err
	})
	if err != nil {
		t.Fatalf("list audit events: %v", err)
	}
	return events
}

func signTestJWT(t *testing.T, userId int, scope, clientId string, ttl time.Duration) string {
	t.Helper()
	now := time.Now()
	claims := services.JWTClaims{
		UserId:   userId,
		Email:    "agent@example.com",
		Scope:    scope,
		ClientId: clientId,
		RegisteredClaims: jwt.RegisteredClaims{
			ExpiresAt: jwt.NewNumericDate(now.Add(ttl)),
			IssuedAt:  jwt.NewNumericDate(now),
			NotBefore: jwt.NewNumericDate(now),
		},
	}
	token, err := jwt.NewWithClaims(jwt.SigningMethodHS256, claims).SignedString([]byte(agentTestSecret))
	if err != nil {
		t.Fatalf("sign jwt: %v", err)
	}
	return token
}

func errorMessage(rec *httptest.ResponseRecorder) string {
	var body struct {
		Error string `json:"error"`
	}
	_ = json.Unmarshal(rec.Body.Bytes(), &body)
	return body.Error
}

func TestAgentGate_readTokenReadsButCannotWrite(t *testing.T) {
	f := setupAgentFixture(t)
	read := f.pat(t, models.ScopeRead)

	if rec := f.do(t, read, http.MethodGet, "/api/projects", nil); rec.Code != http.StatusOK {
		t.Fatalf("read token GET /api/projects = %d %s", rec.Code, rec.Body.String())
	}

	f.setAgentWrites(t, true)
	rec := f.archive(t, read)
	if rec.Code != http.StatusForbidden || !strings.Contains(errorMessage(rec), "read-only") {
		t.Fatalf("read token archive = %d %q, want 403 read-only", rec.Code, errorMessage(rec))
	}
	if got := rec.Header().Get("WWW-Authenticate"); !strings.Contains(got, `scope="traceway:write"`) {
		t.Errorf("insufficient scope challenge missing: %q", got)
	}
	if events := f.auditEvents(t); len(events) != 0 {
		t.Errorf("a scope rejection must not reach the audit log, got %d events", len(events))
	}
}

func TestAgentGate_routesOutsideAllowlistAreDenied(t *testing.T) {
	f := setupAgentFixture(t)
	f.setAgentWrites(t, true)
	write := f.pat(t, models.ScopeWrite)

	for _, tc := range []struct{ method, path string }{
		{http.MethodPost, "/api/device/approve"},
		{http.MethodPost, "/api/oauth/approve"},
		{http.MethodDelete, "/api/projects?projectId=" + f.project.Id.String()},
		{http.MethodPut, "/api/organizations/" + itoa(f.orgId) + "/agent-access"},
		{http.MethodGet, "/api/me/login-bundle"},
	} {
		rec := f.do(t, write, tc.method, tc.path, map[string]any{})
		if rec.Code != http.StatusForbidden || !strings.Contains(errorMessage(rec), "not available") {
			t.Errorf("%s %s with a write token = %d %q, want 403 not available", tc.method, tc.path, rec.Code, errorMessage(rec))
		}
	}
}

func TestAgentGate_agentsCreateReadTokensOnly(t *testing.T) {
	f := setupAgentFixture(t)
	read, write := f.pat(t, models.ScopeRead), f.pat(t, models.ScopeWrite)
	path := "/api/personal-access-tokens?projectId=" + f.project.Id.String()
	body := map[string]any{"name": "embed"}

	if rec := f.do(t, write, http.MethodPost, path, body); rec.Code != http.StatusForbidden || !strings.Contains(errorMessage(rec), "turned off") {
		t.Fatalf("before opt-in = %d %q", rec.Code, errorMessage(rec))
	}
	f.setAgentWrites(t, true)
	if rec := f.do(t, read, http.MethodPost, path, body); rec.Code != http.StatusForbidden || !strings.Contains(errorMessage(rec), "read-only") {
		t.Fatalf("read token minting = %d %q", rec.Code, errorMessage(rec))
	}
	if rec := f.do(t, write, http.MethodPost, "/api/personal-access-tokens", body); rec.Code != http.StatusBadRequest {
		t.Fatalf("minting without projectId = %d", rec.Code)
	}
	days := 30
	for _, b := range []map[string]any{{"name": "w", "scope": "write", "expiresInDays": days}, {"name": "w", "scope": models.ScopeWrite, "expiresInDays": days}} {
		if rec := f.do(t, write, http.MethodPost, path, b); rec.Code != http.StatusForbidden || !strings.Contains(errorMessage(rec), "read tokens only") {
			t.Fatalf("agent write token %v = %d %q", b, rec.Code, errorMessage(rec))
		}
	}

	rec := f.do(t, write, http.MethodPost, path, body)
	var created models.CreatePATResponse
	if err := json.Unmarshal(rec.Body.Bytes(), &created); err != nil || rec.Code != http.StatusCreated || !strings.HasPrefix(created.Token, "twp_") || created.Scope != models.ScopeRead || created.ExpiresAt != nil {
		t.Fatalf("agent read token = %d %s", rec.Code, rec.Body.String())
	}
	if rec := f.do(t, created.Token, http.MethodGet, "/api/personal-access-tokens", nil); rec.Code != http.StatusOK || !strings.Contains(rec.Body.String(), created.Id) || strings.Contains(rec.Body.String(), created.Token) {
		t.Fatalf("list with the new token = %d %s", rec.Code, rec.Body.String())
	}
	accepted := 0
	for _, event := range f.auditEvents(t) {
		if event.Route == "/api/personal-access-tokens" && event.StatusCode == http.StatusCreated {
			accepted++
		}
	}
	if accepted != 1 {
		t.Errorf("accepted token creations in the audit log = %d, want 1", accepted)
	}
}

func TestAgentGate_writeNeedsOrganizationOptIn(t *testing.T) {
	f := setupAgentFixture(t)
	write := f.pat(t, models.ScopeWrite)

	rec := f.archive(t, write)
	if rec.Code != http.StatusForbidden || !strings.Contains(errorMessage(rec), "turned off") {
		t.Fatalf("write before opt-in = %d %q, want 403 turned off", rec.Code, errorMessage(rec))
	}

	f.setAgentWrites(t, true)
	if rec := f.archive(t, write); rec.Code != http.StatusOK {
		t.Fatalf("write after opt-in = %d %s", rec.Code, rec.Body.String())
	}

	events := f.auditEvents(t)
	if len(events) != 2 {
		t.Fatalf("audit events = %d, want 2 (the refused and the accepted write)", len(events))
	}
	accepted, refused := events[0], events[1]
	if accepted.StatusCode != http.StatusOK || refused.StatusCode != http.StatusForbidden {
		t.Errorf("audit statuses = %d, %d; want 200 then 403 (newest first)", accepted.StatusCode, refused.StatusCode)
	}
	if accepted.CredentialKind != middleware.CredentialPAT || accepted.Route != "/api/exception-stack-traces/archive" || accepted.ProjectName != "agent-project" || accepted.UserEmail != "agent@example.com" || accepted.CredentialName != "test traceway:write" {
		t.Errorf("audit row = %+v", accepted)
	}
}

func TestAgentGate_writeToForeignProjectIsRefused(t *testing.T) {
	f := setupAgentFixture(t)
	f.setAgentWrites(t, true)
	write := f.pat(t, models.ScopeWrite)

	rec := f.do(t, write, http.MethodPost, f.archivePath(f.otherProject), map[string]any{"hashes": []string{"abcdef0123456789"}})
	if rec.Code != http.StatusForbidden {
		t.Fatalf("write to a foreign org's project = %d, want 403", rec.Code)
	}
	if events := f.auditEvents(t); len(events) != 0 {
		t.Errorf("a foreign project write must not be recorded in this org, got %d", len(events))
	}
}

func TestAgentGate_jwtKinds(t *testing.T) {
	f := setupAgentFixture(t)
	f.setAgentWrites(t, true)

	session, err := services.GenerateToken(f.userId, "agent@example.com")
	if err != nil {
		t.Fatal(err)
	}
	if rec := f.archive(t, session); rec.Code != http.StatusOK {
		t.Fatalf("dashboard session archive = %d %s", rec.Code, rec.Body.String())
	}
	if rec := f.do(t, session, http.MethodGet, "/api/me/login-bundle", nil); rec.Code == http.StatusForbidden {
		t.Errorf("dashboard sessions must not be held to the agent allowlist")
	}
	if n := len(f.auditEvents(t)); n != 0 {
		t.Errorf("dashboard writes are not agent writes, got %d audit rows", n)
	}

	legacy := signTestJWT(t, f.userId, "", "", 15*time.Minute)
	if rec := f.archive(t, legacy); rec.Code != http.StatusForbidden {
		t.Errorf("unscoped 15-minute token archive = %d, want 403 (held to read)", rec.Code)
	}

	readOAuth := signTestJWT(t, f.userId, models.ScopeRead, "traceway-cli", 15*time.Minute)
	if rec := f.archive(t, readOAuth); rec.Code != http.StatusForbidden {
		t.Errorf("read OAuth token archive = %d, want 403", rec.Code)
	}

	writeOAuth := signTestJWT(t, f.userId, models.ScopeWrite, "traceway-cli-write", 15*time.Minute)
	if rec := f.archive(t, writeOAuth); rec.Code != http.StatusOK {
		t.Fatalf("write OAuth token archive = %d %s", rec.Code, rec.Body.String())
	}
	events := f.auditEvents(t)
	if len(events) != 1 || events[0].CredentialKind != middleware.CredentialOAuth || events[0].CredentialRef != "traceway-cli-write" {
		t.Errorf("OAuth write audit = %+v", events)
	}
}

func (f *agentFixture) member(t *testing.T, email, role string) (userId int, writeToken, session string) {
	t.Helper()
	user, err := db.ExecuteTransaction(func(tx *sql.Tx) (*models.User, error) {
		u, err := transactional.UserRepository.Create(tx, email, email, "x")
		if err != nil {
			return nil, err
		}
		_, err = transactional.OrganizationRepository.AddUser(tx, f.orgId, u.Id, role)
		return u, err
	})
	if err != nil {
		t.Fatalf("create member: %v", err)
	}
	writeToken = "tww_" + uuid.NewString()
	expires := time.Now().Add(time.Hour)
	_, err = db.ExecuteTransaction(func(tx *sql.Tx) (struct{}, error) {
		return struct{}{}, transactional.PersonalAccessTokenRepository.Create(tx, uuid.NewString(), writeToken, writeToken[:12], user.Id, "member write", models.ScopeWrite, &expires)
	})
	if err != nil {
		t.Fatalf("create member pat: %v", err)
	}
	session, err = services.GenerateToken(user.Id, email)
	if err != nil {
		t.Fatal(err)
	}
	return user.Id, writeToken, session
}

func TestAgentGate_readonlyMemberWriteTokenStillNeedsWriteRole(t *testing.T) {
	f := setupAgentFixture(t)
	f.setAgentWrites(t, true)
	_, write, _ := f.member(t, "readonly@example.com", "readonly")

	rec := f.archive(t, write)
	if rec.Code != http.StatusForbidden {
		t.Fatalf("readonly member's write token archive = %d, want 403 from the role check after the gate", rec.Code)
	}
	events := f.auditEvents(t)
	if len(events) != 1 || events[0].StatusCode != http.StatusForbidden || events[0].UserEmail != "readonly@example.com" {
		t.Errorf("the refused write must be audited with its 403, got %+v", events)
	}
}

func TestAgentAccessSettings_adminOnly(t *testing.T) {
	f := setupAgentFixture(t)
	_, _, session := f.member(t, "user@example.com", "user")
	base := "/api/organizations/" + itoa(f.orgId)

	if rec := f.do(t, session, http.MethodPut, base+"/agent-access", map[string]any{"agentWriteEnabled": true}); rec.Code != http.StatusForbidden {
		t.Errorf("non-admin agent-access toggle = %d, want 403", rec.Code)
	}
	if rec := f.do(t, session, http.MethodGet, base+"/agent-activity", nil); rec.Code != http.StatusForbidden {
		t.Errorf("non-admin agent activity = %d, want 403", rec.Code)
	}
	enabled, err := db.ExecuteTransaction(func(tx *sql.Tx) (bool, error) {
		return transactional.OrganizationRepository.GetAgentWriteEnabled(tx, f.orgId)
	})
	if err != nil || enabled {
		t.Errorf("agent writes enabled = %v (%v), want still off", enabled, err)
	}
}

func TestDeviceLookup_reportsRequestedScope(t *testing.T) {
	f := setupAgentFixture(t)
	session, err := services.GenerateToken(f.userId, "agent@example.com")
	if err != nil {
		t.Fatal(err)
	}
	for client, want := range map[string]string{"traceway-cli": models.ScopeRead, "traceway-cli-write": models.ScopeWrite} {
		da, err := authserver.CreateDeviceAuth(context.Background(), client, "http://localhost")
		if err != nil {
			t.Fatalf("create device auth for %s: %v", client, err)
		}
		rec := f.do(t, session, http.MethodGet, "/api/device?user_code="+url.QueryEscape(da.UserCode), nil)
		var body models.DeviceLookupResponse
		_ = json.Unmarshal(rec.Body.Bytes(), &body)
		if rec.Code != http.StatusOK || body.Scope != want {
			t.Errorf("%s lookup = %d scope %q, want %q (the approval screen's write warning depends on it)", client, rec.Code, body.Scope, want)
		}
	}
}

func TestAgentConsentLookups_nameTheApprovingAccount(t *testing.T) {
	f := setupAgentFixture(t)
	f.setAgentWrites(t, true)
	session, err := services.GenerateToken(f.userId, "agent@example.com")
	if err != nil {
		t.Fatal(err)
	}
	client, err := db.ExecuteTransaction(func(tx *sql.Tx) (*models.OauthClient, error) {
		return authserver.RegisterClient(tx, "Claude Code (traceway)", []string{"http://localhost:5000/callback"})
	})
	if err != nil {
		t.Fatalf("register client: %v", err)
	}
	da, err := authserver.CreateDeviceAuth(context.Background(), "traceway-cli", "http://localhost")
	if err != nil {
		t.Fatalf("create device auth: %v", err)
	}

	var oauthBody models.OauthClientLookupResponse
	rec := f.do(t, session, http.MethodGet, "/api/oauth/client?client_id="+url.QueryEscape(client.Id), nil)
	_ = json.Unmarshal(rec.Body.Bytes(), &oauthBody)
	var deviceBody models.DeviceLookupResponse
	rec2 := f.do(t, session, http.MethodGet, "/api/device?user_code="+url.QueryEscape(da.UserCode), nil)
	_ = json.Unmarshal(rec2.Body.Bytes(), &deviceBody)
	if rec.Code != http.StatusOK || rec2.Code != http.StatusOK {
		t.Fatalf("lookups = %d / %d", rec.Code, rec2.Code)
	}

	for name, g := range map[string]*models.AgentGrantee{"oauth": oauthBody.Grantee, "device": deviceBody.Grantee} {
		if g == nil || g.Email != "agent@example.com" || g.Name != "Agent Owner" {
			t.Fatalf("%s grantee = %+v, want the signed-in user", name, g)
		}
		if len(g.Organizations) != 1 {
			t.Fatalf("%s organizations = %+v, want only the user's own organization", name, g.Organizations)
		}
		o := g.Organizations[0]
		if o.Id != f.orgId || o.Name != "agent-org" || o.Role != "owner" || !o.AgentWriteEnabled || o.ProjectCount != 1 {
			t.Errorf("%s organization = %+v", name, o)
		}
	}
}

func TestAgentAccessSettings(t *testing.T) {
	f := setupAgentFixture(t)
	session, err := services.GenerateToken(f.userId, "agent@example.com")
	if err != nil {
		t.Fatal(err)
	}
	base := "/api/organizations/" + itoa(f.orgId)

	rec := f.do(t, session, http.MethodGet, base+"/settings", nil)
	if rec.Code != http.StatusOK || !strings.Contains(rec.Body.String(), `"agentWriteEnabled":false`) {
		t.Fatalf("settings = %d %s", rec.Code, rec.Body.String())
	}
	if rec := f.do(t, session, http.MethodPut, base+"/agent-access", map[string]any{}); rec.Code != http.StatusUnprocessableEntity {
		t.Errorf("missing flag = %d, want 422", rec.Code)
	}
	if rec := f.do(t, session, http.MethodPut, base+"/agent-access", map[string]any{"agentWriteEnabled": true}); rec.Code != http.StatusOK {
		t.Fatalf("enable = %d %s", rec.Code, rec.Body.String())
	}
	if rec := f.do(t, session, http.MethodGet, base+"/settings", nil); !strings.Contains(rec.Body.String(), `"agentWriteEnabled":true`) {
		t.Errorf("settings after enable = %s", rec.Body.String())
	}

	write := f.pat(t, models.ScopeWrite)
	f.archive(t, write)
	rec = f.do(t, session, http.MethodGet, base+"/agent-activity", nil)
	if rec.Code != http.StatusOK || !strings.Contains(rec.Body.String(), `"total":1`) {
		t.Errorf("agent activity = %d %s", rec.Code, rec.Body.String())
	}
}

func TestPATCreation_scopes(t *testing.T) {
	f := setupAgentFixture(t)
	session, err := services.GenerateToken(f.userId, "agent@example.com")
	if err != nil {
		t.Fatal(err)
	}
	days := 30
	tooLong := 120

	rec := f.do(t, session, http.MethodPost, "/api/personal-access-tokens", map[string]any{"name": "default"})
	if rec.Code != http.StatusCreated || !strings.Contains(rec.Body.String(), `"token":"twp_`) || !strings.Contains(rec.Body.String(), `"scope":"traceway:read"`) {
		t.Errorf("default PAT = %d %s", rec.Code, rec.Body.String())
	}
	rec = f.do(t, session, http.MethodPost, "/api/personal-access-tokens", map[string]any{"name": "w", "scope": "write", "expiresInDays": days})
	if rec.Code != http.StatusCreated || !strings.Contains(rec.Body.String(), `"token":"tww_`) {
		t.Errorf("write PAT = %d %s", rec.Code, rec.Body.String())
	}
	for _, body := range []map[string]any{
		{"name": "w", "scope": "write"},
		{"name": "w", "scope": "write", "expiresInDays": tooLong},
		{"name": "w", "scope": "admin"},
	} {
		if rec := f.do(t, session, http.MethodPost, "/api/personal-access-tokens", body); rec.Code != http.StatusUnprocessableEntity {
			t.Errorf("PAT %v = %d, want 422", body, rec.Code)
		}
	}
	rec = f.do(t, session, http.MethodGet, "/api/personal-access-tokens", nil)
	if !strings.Contains(rec.Body.String(), `"scope":"traceway:write"`) {
		t.Errorf("PAT list should carry scopes: %s", rec.Body.String())
	}
}

func TestPasswordLogin_scopedLoginIsARevocableTokenSet(t *testing.T) {
	f := setupAgentFixture(t)
	hash, err := services.HashPassword("cli-password-1")
	if err != nil {
		t.Fatal(err)
	}
	if _, err := db.ExecuteTransaction(func(tx *sql.Tx) (*models.User, error) {
		return transactional.UserRepository.Create(tx, "cli@example.com", "CLI User", hash)
	}); err != nil {
		t.Fatal(err)
	}

	rec := f.do(t, "", http.MethodPost, "/api/login", map[string]any{"email": "cli@example.com", "password": "cli-password-1", "scope": models.ScopeWrite})
	if rec.Code != http.StatusOK {
		t.Fatalf("scoped login = %d %s", rec.Code, rec.Body.String())
	}
	var res struct {
		Token        string `json:"token"`
		RefreshToken string `json:"refreshToken"`
		ExpiresIn    int    `json:"expiresIn"`
	}
	_ = json.Unmarshal(rec.Body.Bytes(), &res)
	claims, err := services.ValidateToken(res.Token)
	if err != nil {
		t.Fatalf("scoped login token: %v", err)
	}
	if claims.Scope != models.ScopeWrite || claims.ClientId != "traceway-cli-write" {
		t.Errorf("claims = scope %q cid %q, want the write scope from traceway-cli-write", claims.Scope, claims.ClientId)
	}
	if !strings.HasPrefix(res.RefreshToken, "twr_") || res.ExpiresIn <= 0 || res.ExpiresIn > 3600 {
		t.Errorf("scoped login must be a short access token plus a refresh token, got refresh %q expiresIn %d", res.RefreshToken, res.ExpiresIn)
	}

	if rec := f.do(t, "", http.MethodPost, "/api/auth/logout", map[string]any{"refresh_token": res.RefreshToken}); rec.Code != http.StatusOK {
		t.Fatalf("logout = %d %s", rec.Code, rec.Body.String())
	}
	if rec := f.do(t, "", http.MethodPost, "/api/auth/token", map[string]any{"grant_type": "refresh_token", "refresh_token": res.RefreshToken}); rec.Code != http.StatusBadRequest {
		t.Errorf("refresh after logout = %d %s, want 400", rec.Code, rec.Body.String())
	}

	rec = f.do(t, "", http.MethodPost, "/api/login", map[string]any{"email": "cli@example.com", "password": "cli-password-1"})
	if rec.Code != http.StatusOK || strings.Contains(rec.Body.String(), "refreshToken") {
		t.Errorf("an unscoped login stays a dashboard session: %d %s", rec.Code, rec.Body.String())
	}
}

func TestNotificationRuleToggle_explicitStateIsIdempotent(t *testing.T) {
	f := setupAgentFixture(t)
	f.setAgentWrites(t, true)
	now := time.Now().UTC()
	ruleId, err := db.ExecuteTransaction(func(tx *sql.Tx) (int, error) {
		channelId, err := transactional.NotificationChannelRepository.Create(tx, &models.NotificationChannel{ProjectId: f.project.Id, Name: "mail", ChannelType: "email", Config: json.RawMessage(`{}`), Enabled: true, CreatedAt: now, UpdatedAt: now})
		if err != nil {
			return 0, err
		}
		return transactional.NotificationRuleRepository.Create(tx, &models.NotificationRule{ProjectId: f.project.Id, ChannelId: channelId, Name: "p95", RuleType: "endpoint_p95_threshold", Config: json.RawMessage(`{}`), Enabled: true, Severity: "warning", CreatedAt: now, UpdatedAt: now})
	})
	if err != nil {
		t.Fatal(err)
	}
	path := "/api/notification-rules/" + itoa(ruleId) + "/toggle?projectId=" + f.project.Id.String()
	write := f.pat(t, models.ScopeWrite)
	session, err := services.GenerateToken(f.userId, "agent@example.com")
	if err != nil {
		t.Fatal(err)
	}

	for _, step := range []struct {
		name  string
		token string
		body  map[string]any
		want  string
	}{
		{"enable an enabled rule", write, map[string]any{"enabled": true}, `"enabled":true`},
		{"disable", write, map[string]any{"enabled": false}, `"enabled":false`},
		{"disable again", write, map[string]any{"enabled": false}, `"enabled":false`},
		{"dashboard flip", session, map[string]any{}, `"enabled":true`},
	} {
		rec := f.do(t, step.token, http.MethodPost, path, step.body)
		if rec.Code != http.StatusOK || !strings.Contains(rec.Body.String(), step.want) {
			t.Errorf("%s = %d %s, want %s", step.name, rec.Code, rec.Body.String(), step.want)
		}
	}
}

func TestNotificationRuleUpdate_changedConditionEndsTheCooldown(t *testing.T) {
	f := setupAgentFixture(t)
	f.setAgentWrites(t, true)
	token := f.pat(t, models.ScopeWrite)
	scope := "?projectId=" + f.project.Id.String()
	now := time.Now().UTC()
	rule := &models.NotificationRule{ProjectId: f.project.Id, Name: "errors", RuleType: "error_rate_threshold", Config: json.RawMessage(`{"thresholdPercent":5}`), Enabled: true, CooldownMinutes: 60, CreatedAt: now, UpdatedAt: now}
	_, err := db.ExecuteTransaction(func(tx *sql.Tx) (bool, error) {
		var err error
		if rule.ChannelId, err = transactional.NotificationChannelRepository.Create(tx, &models.NotificationChannel{ProjectId: f.project.Id, Name: "Ops", ChannelType: "slack", Config: json.RawMessage(`{}`), Enabled: true, CreatedAt: now, UpdatedAt: now}); err != nil {
			return false, err
		}
		if rule.Id, err = transactional.NotificationRuleRepository.Create(tx, rule); err != nil {
			return false, err
		}
		return transactional.NotificationCooldownRepository.Claim(tx, rule.Id, "", time.Hour, now)
	})
	if err != nil {
		t.Fatal(err)
	}
	update := func(threshold int) *models.NotificationCooldown {
		t.Helper()
		body := map[string]any{"name": "renamed", "channelId": rule.ChannelId, "ruleType": rule.RuleType, "config": map[string]any{"thresholdPercent": threshold}, "cooldownMinutes": 60}
		if rec := f.do(t, token, "PUT", "/api/notification-rules/"+itoa(rule.Id)+scope, body); rec.Code != 200 {
			t.Fatalf("update = %d %s", rec.Code, rec.Body.String())
		}
		cooldown, err := db.ExecuteTransaction(func(tx *sql.Tx) (*models.NotificationCooldown, error) {
			return transactional.NotificationCooldownRepository.FindLatest(tx, rule.Id)
		})
		if err != nil {
			t.Fatal(err)
		}
		return cooldown
	}
	if update(5) == nil {
		t.Fatal("a rename must keep the cooldown")
	}
	if update(10) != nil {
		t.Fatal("a changed condition must end the cooldown")
	}
}

func TestPostMortemUpdate_staleExpectedUpdatedAtConflicts(t *testing.T) {
	f := setupAgentFixture(t)
	session, err := services.GenerateToken(f.userId, "agent@example.com")
	if err != nil {
		t.Fatal(err)
	}
	pm := createTestPostMortem(t, f.orgId, f.project.Id, "Outage", "draft", nil, nil)
	path := "/api/post-mortems/" + itoa(pm.Id) + "?projectId=" + f.project.Id.String()

	read := func() time.Time {
		t.Helper()
		var doc struct {
			UpdatedAt time.Time `json:"updatedAt"`
		}
		rec := f.do(t, session, http.MethodGet, path, nil)
		if err := json.Unmarshal(rec.Body.Bytes(), &doc); err != nil || doc.UpdatedAt.IsZero() {
			t.Fatalf("get post-mortem = %d %s", rec.Code, rec.Body.String())
		}
		return doc.UpdatedAt
	}
	seen := read()

	if rec := f.do(t, session, http.MethodPut, path, map[string]any{"title": "Outage", "contentMd": "edited in the dashboard", "tags": []string{}}); rec.Code != http.StatusOK {
		t.Fatalf("dashboard update = %d %s", rec.Code, rec.Body.String())
	}
	if rec := f.do(t, session, http.MethodPut, path, map[string]any{"title": "Outage", "contentMd": "agent edit", "tags": []string{}, "expectedUpdatedAt": seen}); rec.Code != http.StatusConflict {
		t.Fatalf("update from a stale read = %d %s, want 409", rec.Code, rec.Body.String())
	}
	if rec := f.do(t, session, http.MethodPut, path, map[string]any{"title": "Outage", "contentMd": "agent edit", "tags": []string{}, "expectedUpdatedAt": read()}); rec.Code != http.StatusOK {
		t.Fatalf("update from a fresh read = %d %s", rec.Code, rec.Body.String())
	}
}

func itoa(n int) string {
	b, _ := json.Marshal(n)
	return string(b)
}

func TestBrowserProbeWritesRequireDashboardSession(t *testing.T) {
	f := setupAgentFixture(t)
	f.setAgentWrites(t, true)
	previous := config.Config.SyntheticsBrowserMode
	config.Config.SyntheticsBrowserMode = "remote"
	t.Cleanup(func() { config.Config.SyntheticsBrowserMode = previous })

	session := signTestJWT(t, f.userId, "", "", 7*24*time.Hour)
	pat := f.pat(t, models.ScopeWrite)
	oauth := signTestJWT(t, f.userId, models.ScopeWrite, "traceway-cli-write", time.Minute)
	path := "/api/synthetics/checks"
	query := "?projectId=" + f.project.Id.String()
	probe := map[string]any{"script": "reviewed test", "env": map[string]string{"REGION": "west"}}
	body := map[string]any{"name": "Checkout", "checkType": "browser", "enabled": false, "config": probe, "intervalSeconds": 60, "timeoutSeconds": 5, "failureThreshold": 2}
	for _, token := range []string{pat, oauth} {
		rec := f.do(t, token, http.MethodPost, path+query, body)
		if rec.Code != http.StatusForbidden || errorMessage(rec) != browserProbeWriteMessage {
			t.Fatalf("agent created paused browser monitor: %d %s", rec.Code, rec.Body.String())
		}
	}
	rec := f.do(t, session, http.MethodPost, path+query, body)
	var check models.SyntheticCheck
	if rec.Code != http.StatusCreated || json.Unmarshal(rec.Body.Bytes(), &check) != nil || check.Id == 0 {
		t.Fatalf("dashboard create: %d %s", rec.Code, rec.Body.String())
	}
	target := path + "/" + itoa(check.Id) + query
	body["checkType"] = "http"
	for _, replacement := range []any{nil, map[string]string{"script": "replacement"}, map[string]any{"env": map[string]string{"REGION": "east"}}} {
		body["config"] = replacement
		rec := f.do(t, oauth, http.MethodPut, target, body)
		if rec.Code != http.StatusForbidden || errorMessage(rec) != browserProbeWriteMessage {
			t.Fatalf("agent config replacement: %d %s", rec.Code, rec.Body.String())
		}
	}
	delete(body, "config")
	body["name"], body["enabled"], body["intervalSeconds"] = "Checkout EU", true, 120
	rec = f.do(t, pat, http.MethodPut, target, body)
	var updated models.SyntheticCheck
	if rec.Code != http.StatusOK || json.Unmarshal(rec.Body.Bytes(), &updated) != nil || !updated.Enabled || updated.Name != "Checkout EU" || updated.IntervalSeconds != 120 || !bytes.Equal(check.Config, updated.Config) {
		t.Fatalf("agent schedule and state update: %d %s", rec.Code, rec.Body.String())
	}
	body["config"] = map[string]string{"script": "new reviewed test"}
	rec = f.do(t, session, http.MethodPut, target, body)
	if rec.Code != http.StatusOK || !strings.Contains(rec.Body.String(), "new reviewed test") {
		t.Fatalf("dashboard probe update: %d %s", rec.Code, rec.Body.String())
	}
}
