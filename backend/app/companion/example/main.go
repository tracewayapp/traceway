//go:build transactional_pg

// Command example is the smallest application that extends the backend and runs as the Rust
// backend's companion. backend-rust/tests/companion.py drives the two together.
package main

import (
	"database/sql"
	"fmt"
	"io"
	"net"
	"net/http"
	"os"
	"strings"
	"sync"
	"time"

	tracewaybackend "github.com/tracewayapp/traceway/backend/v2"
	"github.com/tracewayapp/traceway/backend/v2/app/controllers"
	"github.com/tracewayapp/traceway/backend/v2/app/hooks"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"
	"github.com/tracewayapp/traceway/backend/v2/app/models"

	"github.com/gin-gonic/gin"
)

const limit = 2

var state struct {
	sync.Mutex
	created    []string
	cookies    []string
	alerts     []hooks.Alert
	usage      map[string]*hooks.ReportEvent
	permission hooks.IngestPermission
	failing    bool
}

// counted refuses the row after the second.
func counted(what, query string) func(*sql.Tx, int) error {
	return func(tx *sql.Tx, id int) error {
		var n int
		if err := tx.QueryRow(query, id).Scan(&n); err != nil {
			return err
		}
		if n >= limit {
			return &controllers.LimitExceededError{Message: fmt.Sprintf("Your plan includes %d %s.", limit, what)}
		}
		return nil
	}
}

func main() {
	state.usage = map[string]*hooks.ReportEvent{}
	state.permission = hooks.IngestPermission{Exceptions: true, Data: true, Replay: true}

	controllers.ProjectLimitHook = counted("projects", "SELECT count(*) FROM projects WHERE organization_id = $1")
	controllers.MemberLimitHook = counted("members", "SELECT (SELECT count(*) FROM organization_users WHERE organization_id = $1) + (SELECT count(*) FROM invitations WHERE organization_id = $1 AND status = 'pending')")
	controllers.CheckLimitHook = counted("monitors", "SELECT count(*) FROM synthetic_checks c JOIN projects p ON p.id = c.project_id WHERE p.organization_id = $1")
	controllers.OrganizationLimitHook = counted("organizations", "SELECT count(*) FROM organization_users WHERE user_id = $1 AND role = 'owner'")

	controllers.PostRegistrationHooks = append(controllers.PostRegistrationHooks, func(_ *sql.Tx, org *models.Organization, user *models.User) error {
		state.Lock()
		defer state.Unlock()
		if state.failing {
			return fmt.Errorf("the billing provider is down")
		}
		state.created = append(state.created, org.Name+" by "+user.Email)
		return nil
	})
	controllers.PostRegistrationRequestHooks = append(controllers.PostRegistrationRequestHooks, func(c *gin.Context, _ *sql.Tx, _ *models.Organization, _ *models.User) error {
		state.Lock()
		defer state.Unlock()
		state.cookies = append(state.cookies, c.GetHeader("Cookie"))
		return nil
	})
	hooks.RegisterAlertHook(func(_ *sql.Tx, alert hooks.Alert) error {
		state.Lock()
		defer state.Unlock()
		state.alerts = append(state.alerts, alert)
		return nil
	})
	hooks.RegisterReportHook(func(event hooks.ReportEvent) {
		state.Lock()
		defer state.Unlock()
		sum := state.usage[event.ProjectId.String()]
		if sum == nil {
			sum = &hooks.ReportEvent{OrganizationId: event.OrganizationId, ProjectId: event.ProjectId}
			state.usage[event.ProjectId.String()] = sum
		}
		sum.EndpointCount += event.EndpointCount
		sum.ErrorCount += event.ErrorCount
		sum.TaskCount += event.TaskCount
		sum.RecordingCount += event.RecordingCount
		sum.TelemetryBytes += event.TelemetryBytes
		sum.RecordingBytes += event.RecordingBytes
		sum.Exceptions = append(sum.Exceptions, event.Exceptions...)
	})
	hooks.RegisterIngestPermissionHook(func(int) hooks.IngestPermission {
		state.Lock()
		defer state.Unlock()
		return state.permission
	})
	controllers.ExtensionRoutes = append(controllers.ExtensionRoutes, routes)

	go tracewaybackend.ShutdownOnSignal()
	if addr := os.Getenv("TRACEWAY_COMPANION_ADDR"); addr != "" {
		tracewaybackend.RunCompanion(addr)
		return
	}
	tracewaybackend.Run()
}

func routes(api *gin.RouterGroup) {
	example := api.Group("/example")
	example.GET("/state", func(c *gin.Context) {
		state.Lock()
		defer state.Unlock()
		c.JSON(http.StatusOK, gin.H{"created": state.created, "cookies": state.cookies, "alerts": state.alerts, "usage": state.usage})
	})
	example.PUT("/state", func(c *gin.Context) {
		var request struct {
			Exceptions, Data, Replay, Failing bool
		}
		if err := c.ShouldBindJSON(&request); err != nil {
			c.JSON(http.StatusBadRequest, gin.H{"error": err.Error()})
			return
		}
		state.Lock()
		defer state.Unlock()
		state.permission = hooks.IngestPermission{Exceptions: request.Exceptions, Data: request.Data, Replay: request.Replay}
		state.failing = request.Failing
		c.Status(http.StatusNoContent)
	})
	example.GET("/me", middleware.UseAppAuth, func(c *gin.Context) {
		c.JSON(http.StatusOK, gin.H{"user": middleware.GetUserId(c)})
	})
	// Where Traceway Cloud serves AI SRE, which the MCP servers of a Cloud instance read through the API.
	api.GET("/organizations/:organizationId/sre/status", middleware.UseAppAuth, func(c *gin.Context) {
		c.JSON(http.StatusOK, gin.H{"organizationId": 1, "on": true, "state": "on", "slackChannel": "#" + c.Param("organizationId"),
			"projects": []any{}, "working": []any{}, "pageUrl": "https://cloud.tracewayapp.com/sre"})
	})
	example.Any("/echo/*rest", func(c *gin.Context) {
		body, err := io.ReadAll(c.Request.Body)
		if err != nil {
			middleware.RejectBindError(c, err, "invalid body")
			return
		}
		c.Header("X-Example", "one")
		c.Writer.Header().Add("Set-Cookie", "a=1")
		c.Writer.Header().Add("Set-Cookie", "b=2")
		c.JSON(http.StatusTeapot, gin.H{"method": c.Request.Method, "uri": c.Request.RequestURI, "host": c.Request.Host,
			"ip": c.ClientIP(), "headers": c.Request.Header, "body": string(body), "length": c.Request.ContentLength})
	})
	// The core's own API, over the listener this request came in at.
	example.GET("/core", func(c *gin.Context) {
		local := c.Request.Context().Value(http.LocalAddrContextKey).(*net.TCPAddr)
		request, err := http.NewRequestWithContext(c.Request.Context(), http.MethodGet, fmt.Sprintf("http://127.0.0.1:%d/api/projects", local.Port), nil)
		if err != nil {
			c.AbortWithError(http.StatusInternalServerError, err)
			return
		}
		request.Header.Set("Authorization", c.GetHeader("Authorization"))
		answer, err := http.DefaultClient.Do(request)
		if err != nil {
			c.AbortWithError(http.StatusBadGateway, err)
			return
		}
		defer answer.Body.Close()
		c.DataFromReader(answer.StatusCode, answer.ContentLength, answer.Header.Get("Content-Type"), answer.Body, nil)
	})
	example.GET("/large", func(c *gin.Context) {
		c.String(http.StatusOK, strings.Repeat("traceway ", 100_000))
	})
	// One event every 200 ms until the client leaves, which "/left" counts.
	example.GET("/stream", func(c *gin.Context) {
		c.Header("Content-Type", "text/event-stream")
		for i := 0; ; i++ {
			fmt.Fprintf(c.Writer, "data: %d\n\n", i)
			c.Writer.Flush()
			select {
			case <-c.Request.Context().Done():
				state.Lock()
				defer state.Unlock()
				state.cookies = append(state.cookies, "left the stream")
				return
			case <-time.After(200 * time.Millisecond):
			}
		}
	})
	example.GET("/redirect", func(c *gin.Context) { c.Redirect(http.StatusFound, "https://example.com/next?a=b") })
}
