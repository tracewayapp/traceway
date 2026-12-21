package companion

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"net/http"
	"sync"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/tracewayapp/traceway/backend/v2/app/controllers"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/hooks"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
)

const (
	organizationCreated = "organization.created"
	alertFired          = "alert.fired"
)

// createdOrganization is the payload of organization.created. Cookie is the request's Cookie
// header, which PostRegistrationRequestHooks may read.
type createdOrganization struct {
	OrganizationId int    `json:"organizationId"`
	UserId         int    `json:"userId"`
	Cookie         string `json:"cookie"`
}

// StartEvents runs the hooks of extension_events: at once, then every poll. The rows of several
// instances are claimed with SKIP LOCKED, so each runs once.
func StartEvents(ctx context.Context, poll time.Duration) {
	go func() {
		defer traceway.Recover()
		ticker := time.NewTicker(poll)
		defer ticker.Stop()
		for {
			runTask(ctx)
			select {
			case <-ctx.Done():
				return
			case <-ticker.C:
			}
		}
	}()
}

var running sync.Mutex

func runTask(ctx context.Context) {
	running.Lock()
	defer running.Unlock()
	traceway.RunTask(ctx, "extension.events", func(ctx context.Context) {
		if RunDueEvents(ctx) == 0 {
			traceway.SkipTask(ctx)
		}
	})
}

// events answers once every event that was due has been tried, by this call or by the poll it
// waited for. The server asks after a registration, whose first page already shows what the hooks
// created. It may stop waiting, which does not stop the hooks.
func events(c *gin.Context) {
	runTask(context.WithoutCancel(c.Request.Context()))
	c.Status(http.StatusNoContent)
}

// RunDueEvents returns how many events it tried. One that fails is rolled back, reported and tried
// again later, waiting twice as long each time up to an hour, and never holds up the ones after it.
// An alert hook's own failure does not count as one: hooks.AlertFired reports and skips it.
func RunDueEvents(ctx context.Context) int {
	for tried := 0; ; tried++ {
		if ctx.Err() != nil {
			return tried
		}
		var id int64
		var kind string
		found, err := db.ExecuteTransactionContext(ctx, func(tx *sql.Tx) (bool, error) {
			var payload []byte
			err := tx.QueryRow("SELECT id, kind, payload FROM extension_events WHERE next_attempt_at <= now() ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED").Scan(&id, &kind, &payload)
			if errors.Is(err, sql.ErrNoRows) {
				return false, nil
			}
			if err != nil {
				return false, err
			}
			if err := runEvent(tx, kind, payload); err != nil {
				return false, err
			}
			_, err = tx.Exec("DELETE FROM extension_events WHERE id = $1", id)
			return true, err
		})
		if err != nil && id == 0 {
			traceway.CaptureExceptionContext(ctx, traceway.NewStackTraceErrorf("failed to claim an extension event: %w", err))
			return tried
		}
		if err != nil {
			traceway.CaptureExceptionContext(ctx, traceway.NewStackTraceErrorf("extension event %d (%s) failed: %w", id, kind, err))
			if err := postpone(ctx, id, err); err != nil {
				traceway.CaptureExceptionContext(ctx, traceway.NewStackTraceErrorf("failed to postpone extension event %d: %w", id, err))
				return tried + 1
			}
			continue
		}
		if !found {
			return tried
		}
	}
}

func postpone(ctx context.Context, id int64, cause error) error {
	_, err := db.ExecuteTransactionContext(ctx, func(tx *sql.Tx) (any, error) {
		return tx.Exec("UPDATE extension_events SET attempts = attempts + 1, last_error = left($2, 1000), next_attempt_at = now() + make_interval(secs => least(power(2, least(attempts, 12)), 3600)) WHERE id = $1", id, cause.Error())
	})
	return err
}

func runEvent(tx *sql.Tx, kind string, payload []byte) (err error) {
	defer func() {
		if r := recover(); r != nil {
			err = fmt.Errorf("hook panicked: %v", r)
		}
	}()
	switch kind {
	case organizationCreated:
		var event createdOrganization
		if err := json.Unmarshal(payload, &event); err != nil {
			return err
		}
		org, err := transactional.OrganizationRepository.FindById(tx, event.OrganizationId)
		if err != nil {
			return err
		}
		user, err := transactional.UserRepository.FindById(tx, event.UserId)
		if err != nil {
			return err
		}
		if org == nil || user == nil {
			return nil // deleted before the hook ran
		}
		c, err := requestWithCookies(event.Cookie)
		if err != nil {
			return err
		}
		return controllers.RunPostRegistrationHooks(c, tx, org, user)
	case alertFired:
		var alert hooks.Alert
		if err := json.Unmarshal(payload, &alert); err != nil {
			return err
		}
		return hooks.AlertFired(tx, alert)
	default:
		return fmt.Errorf("unknown kind %q", kind)
	}
}

// requestWithCookies stands in for the request that created the organization. Nothing a hook
// writes to it is sent.
func requestWithCookies(cookie string) (*gin.Context, error) {
	request, err := http.NewRequest(http.MethodPost, "/", nil)
	if err != nil {
		return nil, err
	}
	if cookie != "" {
		request.Header.Set("Cookie", cookie)
	}
	c := gin.CreateTestContextOnly(discard{header: http.Header{}}, gin.New())
	c.Request = request
	return c, nil
}

type discard struct{ header http.Header }

func (d discard) Header() http.Header         { return d.header }
func (d discard) Write(b []byte) (int, error) { return len(b), nil }
func (d discard) WriteHeader(int)             {}
