package middleware

import (
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/gin-gonic/gin"
	"github.com/google/uuid"
)

func TestPrometheusBasicAuthHandsTheTokenOnAsABearer(t *testing.T) {
	gin.SetMode(gin.TestMode)
	for _, tc := range []struct {
		set  func(*http.Request)
		want string
	}{
		{func(r *http.Request) { r.SetBasicAuth("grafana", "twp_secret") }, "Bearer twp_secret"},
		{func(r *http.Request) { r.Header.Set("Authorization", "Bearer twp_other") }, "Bearer twp_other"},
		{func(r *http.Request) { r.SetBasicAuth("grafana", "") }, "Basic Z3JhZmFuYTo="},
	} {
		router := gin.New()
		var got string
		router.GET("/x", PrometheusBasicAuth, func(c *gin.Context) { got = c.GetHeader("Authorization") })
		req := httptest.NewRequest(http.MethodGet, "/x", nil)
		tc.set(req)
		router.ServeHTTP(httptest.NewRecorder(), req)
		if got != tc.want {
			t.Fatalf("got %q, want %q", got, tc.want)
		}
	}
}

func TestExtractProjectIdPrefersThePath(t *testing.T) {
	gin.SetMode(gin.TestMode)
	inPath, inQuery := uuid.New(), uuid.New()
	router := gin.New()
	var got uuid.UUID
	router.GET("/p/:projectId", func(c *gin.Context) { got = extractProjectId(c) })

	router.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest(http.MethodGet, "/p/"+inPath.String(), nil))
	if got != inPath {
		t.Fatalf("path: got %s", got)
	}
	router.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest(http.MethodGet, "/p/"+inPath.String()+"?projectId="+inQuery.String(), nil))
	if got != inPath {
		t.Fatalf("the project in the path must win: got %s", got)
	}
	router.GET("/q", func(c *gin.Context) { got = extractProjectId(c) })
	router.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest(http.MethodGet, "/q?projectId="+inQuery.String(), nil))
	if got != inQuery {
		t.Fatalf("query: got %s", got)
	}
}

func TestPrometheusErrorsWrapsMiddlewareErrors(t *testing.T) {
	gin.SetMode(gin.TestMode)
	router := gin.New()
	group := router.Group("/p", PrometheusErrors)
	group.GET("/unauthorized", func(c *gin.Context) { c.AbortWithStatus(http.StatusUnauthorized) })
	group.GET("/forbidden", func(c *gin.Context) {
		c.AbortWithStatusJSON(http.StatusForbidden, gin.H{"error": "Access denied"})
	})
	group.GET("/own", func(c *gin.Context) {
		c.JSON(http.StatusBadRequest, gin.H{"status": "error", "errorType": "bad_data", "error": "parse error"})
	})
	group.GET("/ok", func(c *gin.Context) { c.JSON(http.StatusOK, gin.H{"status": "success"}) })

	for path, want := range map[string]struct {
		status int
		body   string
	}{
		"/p/unauthorized": {401, `{"error":"Unauthorized","errorType":"unauthorized","status":"error"}`},
		"/p/forbidden":    {403, `{"error":"Access denied","errorType":"forbidden","status":"error"}`},
		"/p/own":          {400, `{"error":"parse error","errorType":"bad_data","status":"error"}`},
		"/p/ok":           {200, `{"status":"success"}`},
	} {
		w := httptest.NewRecorder()
		router.ServeHTTP(w, httptest.NewRequest(http.MethodGet, path, nil))
		if w.Code != want.status || w.Body.String() != want.body {
			t.Fatalf("%s: %d %s", path, w.Code, w.Body.String())
		}
	}
}
