package middleware

import (
	"net/http"
	"net/http/httptest"
	"runtime"
	"sync"
	"testing"
	"time"

	"github.com/gin-gonic/gin"
)

func TestIngestDrainWaitsAndAllowsSelfMonitoring(t *testing.T) {
	d := ingestDrain{selfAuth: "Bearer self"}
	r := gin.New()
	started, release := make(chan struct{}), make(chan struct{})
	r.POST("/api/otel/v1/logs", func(c *gin.Context) {
		d.run(c, func(c *gin.Context) {
			if c.GetHeader("Authorization") == "Bearer first" {
				close(started)
				<-release
			}
			c.Status(http.StatusNoContent)
		})
	})
	send := func(token string) *httptest.ResponseRecorder {
		request := httptest.NewRequest(http.MethodPost, "/api/otel/v1/logs", nil)
		request.Header.Set("Authorization", "Bearer "+token)
		response := httptest.NewRecorder()
		r.ServeHTTP(response, request)
		return response
	}
	go send("first")
	<-started
	done := make(chan struct{})
	go func() { d.stop(); close(done) }()
	deadline := time.Now().Add(2 * time.Second)
	for d.mu.TryRLock() {
		d.mu.RUnlock()
		if time.Now().After(deadline) {
			close(release)
			t.Fatal("shutdown never began")
		}
		runtime.Gosched()
	}
	select {
	case <-done:
		t.Fatal("returned before the accepted report")
	default:
	}
	for i := 0; i < 2; i++ {
		if res := send("later"); res.Code != http.StatusServiceUnavailable || res.Header().Get("Retry-After") != "2" {
			t.Fatalf("new request while stopping: %+v", res)
		}
		if res := send("self"); res.Code != http.StatusNoContent {
			t.Fatalf("self-monitoring export: %d", res.Code)
		}
		if i == 0 {
			close(release)
			<-done
		}
	}
}

func newAdmissionRouter(capacity int, wait time.Duration, release chan struct{}) *gin.Engine {
	gin.SetMode(gin.TestMode)
	r := gin.New()
	r.POST("/ingest", newIngestAdmission(capacity, wait), func(c *gin.Context) {
		if release != nil {
			<-release
		}
		c.Status(http.StatusOK)
	})
	return r
}

func TestIngestAdmissionPassesUnderCapacity(t *testing.T) {
	r := newAdmissionRouter(2, 50*time.Millisecond, nil)
	w := httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodPost, "/ingest", nil))
	if w.Code != http.StatusOK {
		t.Fatalf("expected 200 under capacity, got %d", w.Code)
	}
}

func TestIngestAdmissionRejectsWhenSaturated(t *testing.T) {
	release := make(chan struct{})
	r := newAdmissionRouter(1, 50*time.Millisecond, release)

	var wg sync.WaitGroup
	wg.Add(1)
	go func() {
		defer wg.Done()
		w := httptest.NewRecorder()
		r.ServeHTTP(w, httptest.NewRequest(http.MethodPost, "/ingest", nil))
	}()

	// Give the goroutine time to acquire the only slot; its handler then
	// blocks on the release channel, guaranteeing saturation below.
	time.Sleep(20 * time.Millisecond)

	w := httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodPost, "/ingest", nil))
	if w.Code != http.StatusServiceUnavailable {
		t.Fatalf("expected 503 when saturated, got %d", w.Code)
	}
	if w.Header().Get("Retry-After") == "" {
		t.Fatalf("expected Retry-After header on 503")
	}

	close(release)
	wg.Wait()

	w2 := httptest.NewRecorder()
	r.ServeHTTP(w2, httptest.NewRequest(http.MethodPost, "/ingest", nil))
	if w2.Code != http.StatusOK {
		t.Fatalf("expected 200 after release, got %d", w2.Code)
	}
}

func TestIngestAdmissionWaiterGetsSlotWhenFreed(t *testing.T) {
	release := make(chan struct{})
	r := newAdmissionRouter(1, 2*time.Second, release)

	var wg sync.WaitGroup
	wg.Add(1)
	go func() {
		defer wg.Done()
		w := httptest.NewRecorder()
		r.ServeHTTP(w, httptest.NewRequest(http.MethodPost, "/ingest", nil))
	}()
	time.Sleep(20 * time.Millisecond)

	go func() {
		time.Sleep(50 * time.Millisecond)
		close(release)
	}()

	w := httptest.NewRecorder()
	r.ServeHTTP(w, httptest.NewRequest(http.MethodPost, "/ingest", nil))
	if w.Code != http.StatusOK {
		t.Fatalf("expected waiting request to get the freed slot, got %d", w.Code)
	}
	wg.Wait()
}

func TestIngestCapacityFollowsSlotsPerCPUUnlessSetExplicitly(t *testing.T) {
	previous := IngestSlotsPerCPU
	t.Cleanup(func() { IngestSlotsPerCPU = previous })

	IngestSlotsPerCPU = 12
	t.Setenv("INGEST_MAX_CONCURRENT", "")
	if got, want := ingestCapacityFromEnv(), runtime.NumCPU()*12; got != want {
		t.Fatalf("capacity = %d, want %d", got, want)
	}
	t.Setenv("INGEST_MAX_CONCURRENT", "7")
	if got := ingestCapacityFromEnv(); got != 7 {
		t.Fatalf("INGEST_MAX_CONCURRENT must win over the per-CPU default, got %d", got)
	}
}
