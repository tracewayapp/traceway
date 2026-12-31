package middleware

import (
	"net/http"
	"os"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/tracewayapp/traceway/backend/v2/app/clientlogs"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
)

// The telemetry ingest path decompresses and decodes every request body it
// accepts; without a bound, a burst of fat OTLP batches holds decoded copies
// of all of them in memory at once and the kernel OOM-kills the process
// (observed on 8 GB hosts under sustained log ingest — and on the DuckDB
// backend the death is followed by a WAL-replay stall on restart during
// which nothing answers). The gate caps concurrent ingest processing. The
// slot is acquired before the body is read, so a waiting request holds only
// a connection; a request that cannot get a slot within the wait window is
// rejected with 503 + Retry-After, which SDKs and OTLP collectors retry.
func newIngestAdmission(capacity int, wait time.Duration) gin.HandlerFunc {
	return newAdmissionGate("ingest", capacity, wait, "ingest saturated, retry later", db.RecordIngestRejected, "2")
}

const (
	admissionWaitersPerSlot = 16
	admissionMinWaiters     = 64
)

// Each gate reports, per export interval and under its name, the largest share
// of its slots that was in use and the longest a request waited for one. Both
// rise before the first rejection, which is the only thing the reject counter
// can show.
func newAdmissionGate(name string, capacity int, wait time.Duration, message string, onReject func(), retryAfter string) gin.HandlerFunc {
	slots := make(chan struct{}, capacity)
	// A waiter holds a connection and a timer, no body, so the room is sized by how many
	// requests the slots can serve inside the wait window, not by memory: at 4x capacity a
	// burst of small requests was turned away within 400ms of a 5s window.
	waiters := make(chan struct{}, max(admissionWaitersPerSlot*capacity, admissionMinWaiters))
	tags := map[string]string{"gate": name}
	admitted := func(waited time.Duration) {
		traceway.CaptureMetricMax("traceway.admission.in_use_pcnt", 100*float64(len(slots))/float64(capacity), tags)
		traceway.CaptureMetricMax("traceway.admission.wait_ms", float64(waited.Microseconds())/1000, tags)
	}
	reject := func(c *gin.Context) {
		if onReject != nil {
			onReject()
		}
		c.Header("Retry-After", retryAfter)
		c.AbortWithStatusJSON(http.StatusServiceUnavailable, gin.H{"error": message})
	}
	return func(c *gin.Context) {
		waitCtx, waitSpan := traceway.StartSpan(c, "admission.wait")
		traceway.SetAttribute(waitCtx, "admission.capacity", strconv.Itoa(capacity))
		defer func() { waitSpan.End() }()
		waitStart := time.Now()
		select {
		case slots <- struct{}{}:
		default:
			select {
			case waiters <- struct{}{}:
			default:
				reject(c)
				return
			}
			timer := time.NewTimer(wait)
			select {
			case slots <- struct{}{}:
				<-waiters
				timer.Stop()
			case <-timer.C:
				<-waiters
				reject(c)
				return
			case <-c.Request.Context().Done():
				<-waiters
				timer.Stop()
				c.Abort()
				return
			}
		}
		admitted(time.Since(waitStart))
		waitSpan.End()
		waitSpan = nil
		restartBodyGuard(c)
		defer func() { <-slots }()
		c.Next()
	}
}

// IngestSlotsPerCPU sizes the ingest gate when INGEST_MAX_CONCURRENT is unset.
// A slot holds a decoded body while the store inserts it, mostly waiting, so
// the bound is memory, not CPU: the default keeps a memory-capped container
// safe, and a binary that knows its host has memory to spare raises it before Run.
var IngestSlotsPerCPU = 4

func ingestCapacityFromEnv() int {
	n := runtime.NumCPU() * IngestSlotsPerCPU
	if n < 4 {
		n = 4
	}
	if v := os.Getenv("INGEST_MAX_CONCURRENT"); v != "" {
		if parsed, err := strconv.Atoi(v); err == nil && parsed > 0 {
			n = parsed
		}
	}
	return n
}

func ingestWaitFromEnv() time.Duration {
	if v := os.Getenv("INGEST_ADMISSION_WAIT_SECONDS"); v != "" {
		if parsed, err := strconv.Atoi(v); err == nil && parsed >= 0 {
			return time.Duration(parsed) * time.Second
		}
	}
	return 5 * time.Second
}

// The gate is built on first use, not at package init: godotenv.Load() runs
// inside run(), after package-level vars initialize, so reading the env here
// eagerly would silently ignore INGEST_* values set via a .env file.
var ingestAdmission = sync.OnceValue(func() gin.HandlerFunc {
	return newIngestAdmission(ingestCapacityFromEnv(), ingestWaitFromEnv())
})

func IngestAdmission(c *gin.Context) {
	activeIngest.run(c, ingestAdmission())
}

// Keep the gate until the handler has published its report hooks. The
// self-monitoring exporter still needs to post to this listener on shutdown.
type ingestDrain struct {
	mu       sync.RWMutex
	stopping bool
	selfAuth string
}

var activeIngest ingestDrain

func InitIngestDrain(selfToken string) {
	if selfToken != "" {
		activeIngest.selfAuth = "Bearer " + selfToken
	}
}

func (d *ingestDrain) run(c *gin.Context, gate gin.HandlerFunc) {
	if d.selfAuth != "" && strings.HasPrefix(c.FullPath(), "/api/otel/v1/") && c.GetHeader("Authorization") == d.selfAuth {
		gate(c)
		return
	}
	if d.mu.TryRLock() {
		defer d.mu.RUnlock()
		if !d.stopping {
			gate(c)
			return
		}
	}
	c.Header("Retry-After", "2")
	c.AbortWithStatusJSON(http.StatusServiceUnavailable, gin.H{"error": "server shutting down, retry later"})
}

func (d *ingestDrain) stop() {
	d.mu.Lock()
	d.stopping = true
	d.mu.Unlock()
}

func DrainIngest() {
	activeIngest.stop()
}

var uploadAdmission = sync.OnceValue(func() gin.HandlerFunc {
	return newAdmissionGate("upload", uploadCapacityFromEnv(), 30*time.Second, "upload queue saturated, retry later", nil, "2")
})

func uploadCapacityFromEnv() int {
	n := 4
	if v := os.Getenv("UPLOAD_MAX_CONCURRENT"); v != "" {
		if parsed, err := strconv.Atoi(v); err == nil && parsed > 0 {
			n = parsed
		}
	}
	return n
}

func UploadAdmission(c *gin.Context) {
	uploadAdmission()(c)
}

func opampCapacityFromEnv() int {
	n := max(runtime.NumCPU()*4, 8)
	if v := os.Getenv("OPAMP_MAX_CONCURRENT"); v != "" {
		if parsed, err := strconv.Atoi(v); err == nil && parsed > 0 {
			n = parsed
		}
	}
	return n
}

// OpAMP polls get their own gate so a wave of polls cannot starve ingest, or the other way round. A rejected poll
// waits a minute: the client keeps its last config meanwhile, so nothing is lost by backing off.
var opampAdmission = sync.OnceValue(func() gin.HandlerFunc {
	return newAdmissionGate("opamp", opampCapacityFromEnv(), time.Second, "remote config is busy, retry later", nil, "60")
})

func OpampAdmission(c *gin.Context) {
	opampAdmission()(c)
}

func clientMetricsCapacityFromEnv() int {
	// A slot costs one body of at most 64 KB, and is held while a phone on a slow
	// network delivers it, so there are many of them.
	n := max(runtime.NumCPU()*64, 256)
	if v := os.Getenv("CLIENT_METRICS_MAX_CONCURRENT"); v != "" {
		if parsed, err := strconv.Atoi(v); err == nil && parsed > 0 {
			n = parsed
		}
	}
	return n
}

// Client metrics get their own gate: a flood of browsers and phones must not take
// slots from backend ingest, or the other way round. A request only touches memory,
// so the gate does not wait: over the limit the answer is an immediate 503 and the
// SDK drops the payload, which metrics are built to survive.
var clientMetricsAdmission = sync.OnceValue(func() gin.HandlerFunc {
	return newAdmissionGate("client_metrics", clientMetricsCapacityFromEnv(), 0, "metrics ingest is busy", nil, "60")
})

// MetricsAdmission picks the gate of the OTLP metrics endpoint by the kind of
// project: client projects go through the client metrics gate, everything else
// through the ingest gate.
func MetricsAdmission(c *gin.Context) {
	if project, ok := c.Get(ProjectContextKey); ok {
		if p, ok := project.(*models.Project); ok && clientlogs.IsClient(p) {
			activeIngest.run(c, clientMetricsAdmission())
			return
		}
	}
	IngestAdmission(c)
}
