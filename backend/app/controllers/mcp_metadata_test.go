package controllers

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"slices"
	"strings"
	"testing"

	"github.com/gin-gonic/gin"
	"github.com/tracewayapp/traceway/backend/v2/app/config"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/services/mcpmount"
)

func TestMCPChallengeAndMetadataMatchServerURL(t *testing.T) {
	const issuer = "https://traceway.example.com"
	previous := config.Config
	config.Config = &config.Cfg{AppBaseURL: issuer}
	t.Cleanup(func() { config.Config = previous })
	const metadata = "/.well-known/oauth-protected-resource"
	engine := gin.New()
	engine.POST(mcpmount.Path, mcpmount.GinHandler(engine, "test", false))
	engine.POST(mcpmount.WritePath, mcpmount.GinHandler(engine, "test", true))
	engine.GET(metadata+mcpmount.Path, WellKnownController.ProtectedResourceMCP)
	engine.GET(metadata+mcpmount.WritePath, WellKnownController.ProtectedResourceMCPWrite)

	for path, scope := range map[string]string{mcpmount.Path: models.ScopeRead, mcpmount.WritePath: models.ScopeWrite} {
		for _, query := range []string{"", "?project=01ea776c-75b5-432e-8eac-606483caef4c", "?project=one%26two%2Bthree"} {
			t.Run(path+query, func(t *testing.T) {
				rec := httptest.NewRecorder()
				engine.ServeHTTP(rec, httptest.NewRequest(http.MethodPost, path+query, nil))
				challenge := rec.Header().Get("WWW-Authenticate")
				url := issuer + metadata + path + query
				if rec.Code != http.StatusUnauthorized || !strings.Contains(challenge, `resource_metadata="`+url+`"`) || !strings.Contains(challenge, `scope="`+scope+`"`) {
					t.Fatalf("unexpected challenge: %d %q", rec.Code, challenge)
				}
				rec = httptest.NewRecorder()
				engine.ServeHTTP(rec, httptest.NewRequest(http.MethodGet, url, nil))
				var doc struct {
					Resource string   `json:"resource"`
					Scopes   []string `json:"scopes_supported"`
					Issuers  []string `json:"authorization_servers"`
				}
				if err := json.Unmarshal(rec.Body.Bytes(), &doc); err != nil {
					t.Fatal(err)
				}
				if rec.Code != http.StatusOK || doc.Resource != issuer+path+query || !slices.Equal(doc.Scopes, []string{scope}) || !slices.Equal(doc.Issuers, []string{issuer}) {
					t.Fatalf("unexpected resource metadata: %d %+v", rec.Code, doc)
				}
			})
		}
	}
}
