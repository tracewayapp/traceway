// Package companion lets an application that embeds this backend and extends it (ExtensionRoutes,
// the hooks, PostStartupHooks) run next to a server that cannot call Go: the experimental Rust
// backend, whose side of this is backend-rust/src/companion.rs.
//
// That server answers every client. It forwards the /api paths it does not know, which are the
// extension's, and reaches the hooks in one of two ways:
//
//   - A hook whose answer it waits for, or that only counts, is a call to an /internal route below.
//   - A hook that writes in the caller's transaction becomes a row of extension_events, stored in
//     that transaction and run here right after it commits (events.go).
package companion

import (
	"crypto/hmac"
	"crypto/sha256"
	"crypto/subtle"
	"database/sql"
	"encoding/hex"
	"errors"
	"fmt"
	"net/http"
	"slices"
	"strconv"
	"strings"
	"sync"

	"github.com/gin-gonic/gin"
	"github.com/tracewayapp/traceway/backend/v2/app/config"
	"github.com/tracewayapp/traceway/backend/v2/app/controllers"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/hooks"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
)

const (
	maxReportBody      = 64 << 20
	maxPendingProjects = 1000
)

// Secret authenticates the server to the companion. Both read JWT_SECRET, so there is nothing more
// to configure, and the derived value is of no use as a signing key.
func Secret() string {
	mac := hmac.New(sha256.New, []byte(config.Config.JWTSecret))
	mac.Write([]byte("traceway-companion"))
	return hex.EncodeToString(mac.Sum(nil))
}

// Register adds the routes only the server calls. It never forwards a client's request to them.
func Register(router gin.IRouter) {
	internal := router.Group("/internal", authenticate)
	internal.GET("/permissions", permissions)
	internal.POST("/limits", limits)
	internal.POST("/reports", reports)
	internal.POST("/events", events)
}

func authenticate(c *gin.Context) {
	presented, ok := strings.CutPrefix(c.GetHeader("Authorization"), "Bearer ")
	if !ok || subtle.ConstantTimeCompare([]byte(presented), []byte(Secret())) != 1 {
		c.AbortWithStatusJSON(http.StatusUnauthorized, gin.H{"error": "unauthorized"})
		return
	}
	c.Next()
}

func permissions(c *gin.Context) {
	organizationId, err := strconv.Atoi(c.Query("organizationId"))
	if err != nil {
		c.JSON(http.StatusBadRequest, gin.H{"error": "invalid organizationId"})
		return
	}
	p := hooks.IngestPermissionFor(organizationId)
	c.JSON(http.StatusOK, gin.H{"exceptions": p.Exceptions, "data": p.Data, "replay": p.Replay})
}

type limitRequest struct {
	Kind string `json:"kind"`
	// Id is the organization's, or the user's for the organization limit.
	Id int `json:"id"`
	// Pending counts the projects the caller has added in the transaction it asks from, which this
	// one cannot see.
	Pending int `json:"pending"`
}

var errDone = errors.New("rolled back on purpose")

// limits answers {"message": ""} when the extension allows one more, otherwise the message the
// hook refuses with.
func limits(c *gin.Context) {
	var request limitRequest
	if err := c.ShouldBindJSON(&request); err != nil || request.Pending < 0 || request.Pending > maxPendingProjects {
		c.JSON(http.StatusBadRequest, gin.H{"error": "invalid limit request"})
		return
	}
	var hook func(*sql.Tx, int) error
	switch request.Kind {
	case "project":
		hook = controllers.ProjectLimitHook
	case "member":
		hook = controllers.MemberLimitHook
	case "check":
		hook = controllers.CheckLimitHook
	case "organization":
		hook = controllers.OrganizationLimitHook
	default:
		c.JSON(http.StatusBadRequest, gin.H{"error": "unknown limit " + strconv.Quote(request.Kind)})
		return
	}
	var limit *controllers.LimitExceededError
	if hook != nil {
		_, err := db.ExecuteTransactionContext(c, func(tx *sql.Tx) (any, error) {
			for range request.Pending {
				if _, err := transactional.ProjectRepository.CreateWithOrganization(tx, "pending", "opentelemetry", request.Id); err != nil {
					return nil, err
				}
			}
			if err := hook(tx, request.Id); err != nil {
				return nil, err
			}
			return nil, errDone
		})
		if !errors.Is(err, errDone) && !errors.As(err, &limit) {
			c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("%s limit hook failed: %w", request.Kind, err))
			return
		}
	}
	message := ""
	if limit != nil {
		message = limit.Message
	}
	c.JSON(http.StatusOK, gin.H{"message": message})
}

// The batches most recently taken in, oldest first.
var taken struct {
	sync.Mutex
	ids []string
}

const takenBatches = 256

func alreadyTaken(id string) bool {
	taken.Lock()
	defer taken.Unlock()
	if slices.Contains(taken.ids, id) {
		return true
	}
	if len(taken.ids) == takenBatches {
		taken.ids = taken.ids[1:]
	}
	taken.ids = append(taken.ids, id)
	return false
}

// reports replays what the server stored since its last call to the report hooks. The server sends
// one exception per project and hash in each batch, while ErrorCount counts them all, and leaves
// AiTraces out. A batch whose answer it missed comes again under the same id and counts once.
func reports(c *gin.Context) {
	c.Request.Body = http.MaxBytesReader(c.Writer, c.Request.Body, maxReportBody)
	var request struct {
		Id      string              `json:"id" binding:"required"`
		Reports []hooks.ReportEvent `json:"reports"`
	}
	if err := c.ShouldBindJSON(&request); err != nil {
		middleware.RejectBindError(c, err, "invalid report")
		return
	}
	if alreadyTaken(request.Id) {
		c.Status(http.StatusNoContent)
		return
	}
	for _, event := range request.Reports {
		broadcast(c, event)
	}
	c.Status(http.StatusNoContent)
}

// A hook that panics must not make the server send the same usage again.
func broadcast(c *gin.Context, event hooks.ReportEvent) {
	defer func() {
		if r := recover(); r != nil {
			traceway.CaptureExceptionContext(c, traceway.NewStackTraceErrorf("report hook panicked: %w", fmt.Errorf("%v", r)))
		}
	}()
	hooks.BroadcastReport(event)
}
