//go:build transactional_pg

package cmd

import (
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/gin-gonic/gin"
	"github.com/tracewayapp/traceway/backend/v2/app/controllers"
	"github.com/tracewayapp/traceway/backend/v2/app/dbtest"
)

func TestCompanionServesOnlyExtensionRoutes(t *testing.T) {
	gin.SetMode(gin.TestMode)
	dbtest.SetupPostgres(t, "../app/migrations/pg")
	before := controllers.ExtensionRoutes
	t.Cleanup(func() { controllers.ExtensionRoutes = before })
	controllers.ExtensionRoutes = []func(*gin.RouterGroup){func(api *gin.RouterGroup) {
		api.GET("/extension/ip", func(c *gin.Context) { c.String(http.StatusOK, c.ClientIP()) })
	}}
	router, err := companionRouter("")
	if err != nil {
		t.Fatal(err)
	}
	for _, test := range []struct {
		path, peer, body string
		status           int
	}{
		{"/health", "127.0.0.1:1", "OK", 200},
		{"/api/extension/ip", "127.0.0.1:1", "203.0.113.9", 200},
		{"/api/extension/ip", "198.51.100.4:1", "198.51.100.4", 200},
		{"/api/projects", "127.0.0.1:1", `{"error":"Not found"}`, 404},
		{"/internal/permissions?organizationId=1", "127.0.0.1:1", `{"error":"unauthorized"}`, 401},
		{"/", "127.0.0.1:1", `{"error":"Not found"}`, 404},
	} {
		request := httptest.NewRequest("GET", test.path, nil)
		request.RemoteAddr = test.peer
		request.Header.Set("X-Forwarded-For", "203.0.113.9")
		response := httptest.NewRecorder()
		router.ServeHTTP(response, request)
		if response.Code != test.status || response.Body.String() != test.body {
			t.Errorf("GET %s from %s = %d %q, want %d %q", test.path, test.peer, response.Code, response.Body, test.status, test.body)
		}
	}
}
