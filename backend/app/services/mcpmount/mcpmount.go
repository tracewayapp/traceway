package mcpmount

import (
	"context"
	"errors"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strconv"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/modelcontextprotocol/go-sdk/auth"
	"github.com/modelcontextprotocol/go-sdk/mcp"

	"github.com/tracewayapp/traceway/backend/v2/app/middleware"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/services/authserver"
	"github.com/tracewayapp/traceway/cli/v2/pkg/client"
	"github.com/tracewayapp/traceway/cli/v2/pkg/mcpserver"
)

const (
	Path      = "/mcp"
	WritePath = "/mcp/write"
)

const patExpiryHorizon = time.Hour

// The SDK keeps every session, with its own server instance, until the client deletes it,
// and most clients never do: a client that reconnects every few seconds grew the process by
// about 50 MB an hour. A session idle this long is closed; its next request answers 404 and
// the client initializes a new one. A var so the test can shorten it.
var sessionIdleTimeout = time.Hour

// RFC 9728 clients compare the metadata resource with the exact server URL.
// Losing the project here makes VS Code fall back to the origin's read and write scopes.
func ResourcePath(path, project string) string {
	if project == "" {
		return path
	}
	return path + "?project=" + url.QueryEscape(project)
}

// GinHandler serves the read-only server at Path, or with write set the server
// at WritePath that also registers the mutating tools and refuses tokens
// without the write scope.
func GinHandler(engine *gin.Engine, version string, write bool) gin.HandlerFunc {
	path := Path
	scope := models.ScopeRead
	if write {
		path = WritePath
		scope = models.ScopeWrite
	}

	loopback := client.New(
		"http://traceway-mcp.internal",
		client.WithHTTPClient(&http.Client{Transport: engineTransport{engine}, Timeout: 60 * time.Second}),
	)

	streamable := mcp.NewStreamableHTTPHandler(func(r *http.Request) *mcp.Server {
		return mcpserver.New(mcpserver.Config{
			Client:           loopback,
			InstanceURL:      authserver.IssuerBaseURLFromHTTPRequest(r),
			Version:          version,
			PerRequestBearer: true,
			AllowWrite:       write,
			DefaultProjectID: r.URL.Query().Get("project"),
			AuthHint:         "the access token was rejected; re-authenticate this MCP connection from your client (OAuth clients refresh automatically; PAT setups need a new token)",
		})
	}, &mcp.StreamableHTTPOptions{SessionTimeout: sessionIdleTimeout})

	return func(c *gin.Context) {
		issuer := authserver.IssuerBaseURLFromRequest(c)
		requireBearer := auth.RequireBearerToken(verifyBearer, &auth.RequireBearerTokenOptions{
			ResourceMetadataURL: issuer + "/.well-known/oauth-protected-resource" + ResourcePath(path, c.Query("project")),
			Scopes:              []string{scope},
		})
		requireBearer(streamable).ServeHTTP(c.Writer, c.Request)
		c.Abort()
	}
}

func verifyBearer(ctx context.Context, token string, _ *http.Request) (*auth.TokenInfo, error) {
	identity, err := middleware.AuthenticateBearer(ctx, token)
	if err != nil {
		if errors.Is(err, middleware.ErrInvalidBearer) {
			return nil, auth.ErrInvalidToken
		}
		return nil, err
	}
	expires := identity.Expires
	if expires.IsZero() {
		expires = time.Now().Add(patExpiryHorizon)
	}
	scopes := []string{models.ScopeRead}
	if identity.HasAgentWriteScope() {
		scopes = append(scopes, models.ScopeWrite)
	}
	return &auth.TokenInfo{
		UserID:     strconv.Itoa(identity.UserId),
		Scopes:     scopes,
		Expiration: expires,
		Extra:      map[string]any{"email": identity.Email},
	}, nil
}

type engineTransport struct {
	handler http.Handler
}

func (t engineTransport) RoundTrip(req *http.Request) (*http.Response, error) {
	rec := httptest.NewRecorder()
	done := make(chan struct{})
	go func() {
		defer close(done)
		t.handler.ServeHTTP(rec, req)
	}()
	select {
	case <-done:
	case <-req.Context().Done():
		return nil, req.Context().Err()
	}
	res := rec.Result()
	res.Request = req
	return res, nil
}
