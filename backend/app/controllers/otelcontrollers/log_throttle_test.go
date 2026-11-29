//go:build !telemetry_ch && !telemetry_duckdb && !transactional_pg

package otelcontrollers

import (
	"bytes"
	"context"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/clientlogs"
	"github.com/tracewayapp/traceway/backend/v2/app/config"
	"github.com/tracewayapp/traceway/backend/v2/app/dbtest"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
	collogspb "go.opentelemetry.io/proto/otlp/collector/logs/v1"
	logspb "go.opentelemetry.io/proto/otlp/logs/v1"
	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"
)

func TestClientLogThrottlePersistsReviewAndReturnsPartialSuccess(t *testing.T) {
	dbtest.SetupSQLite(t)
	setFakeStore(t, nil)
	previous := config.Config
	config.Config = &config.Cfg{}
	t.Cleanup(func() { config.Config = previous })
	for _, encoding := range []string{"application/json", "application/x-protobuf"} {
		t.Run(encoding, func(t *testing.T) {
			project := uuid.New()
			session := uuid.New()
			now := time.Now().UTC()
			records := make([]*logspb.LogRecord, 1003)
			for i := range records {
				records[i] = eventRecord("console.log", now, strKV(attrSessionId, session.String()), strKV("device.id", "device-a"))
			}
			req := eventLogs(browserResource(), records...)
			var payload []byte
			var err error
			if encoding == "application/json" {
				payload, err = protojson.Marshal(req)
			} else {
				payload, err = proto.Marshal(req)
			}
			if err != nil {
				t.Fatal(err)
			}
			post := func() *collogspb.ExportLogsServiceResponse {
				t.Helper()
				recorder := httptest.NewRecorder()
				c, _ := gin.CreateTestContext(recorder)
				c.Request = httptest.NewRequest(http.MethodPost, "/api/otel/v1/logs", bytes.NewReader(payload))
				c.Request.Header.Set("Content-Type", encoding)
				c.Request.RemoteAddr = "192.0.2.55:4321"
				c.Set(middleware.ProjectIdContextKey, project)
				c.Set(middleware.ProjectContextKey, browserProject(project))
				OtelController.ExportLogs(c)
				if recorder.Code != 200 || len(c.Errors) > 0 {
					t.Fatalf("status=%d errors=%v", recorder.Code, c.Errors)
				}
				response := &collogspb.ExportLogsServiceResponse{}
				if encoding == "application/json" {
					err = protojson.Unmarshal(recorder.Body.Bytes(), response)
				} else {
					err = proto.Unmarshal(recorder.Body.Bytes(), response)
				}
				if err != nil {
					t.Fatal(err)
				}
				return response
			}
			if got := post().GetPartialSuccess().GetRejectedLogRecords(); got != 3 {
				t.Fatalf("rejected=%d", got)
			}
			if got := post().GetPartialSuccess().GetRejectedLogRecords(); got != 1003 {
				t.Fatalf("repeat rejected=%d", got)
			}
			_, total, err := telemetry.LogRecordRepository.Search(context.Background(), telemetry.LogSearchParams{ProjectId: project, FromDate: now.Add(-time.Minute), ToDate: now.Add(time.Minute), Page: 1, PageSize: 10})
			if err != nil || total != 1000 {
				t.Fatalf("stored=%d err=%v", total, err)
			}
			issues, err := telemetry.ExceptionStackTraceRepository.FindAllBySessionId(context.Background(), project, session, now)
			if err != nil || len(issues) != 1 {
				t.Fatalf("reviews=%d err=%v", len(issues), err)
			}
			if issues[0].Attributes["client.ip"] != "192.0.2.55" || issues[0].Attributes["device.id"] != "device-a" || issues[0].StackTrace != clientlogs.ReviewMessage {
				t.Fatalf("review=%+v", issues[0])
			}
		})
	}
}

func TestBackendLogsAreNotIPLimited(t *testing.T) {
	records := make([]*logspb.LogRecord, 1001)
	for i := range records {
		records[i] = &logspb.LogRecord{}
	}
	req := eventLogs(nil, records...)
	dropped, review := throttleLogs(&models.Project{Framework: "go"}, uuid.New(), "192.0.2.1", req)
	if dropped != 0 || review != nil || len(req.ResourceLogs[0].ScopeLogs[0].LogRecords) != 1001 {
		t.Fatal("backend logs were limited")
	}
}

// Session and exception events have their own room: ordinary logs over their limit lose only ordinary logs.
func TestThrottlePrioritizesSessionAndExceptionEvents(t *testing.T) {
	records := make([]*logspb.LogRecord, 1001)
	for i := range records {
		records[i] = eventRecord("console.log", time.Now())
	}
	records = append(records, eventRecord(eventSessionStart, time.Now()), eventRecord(eventException, time.Now()))
	req := eventLogs(nil, records...)
	dropped, _ := throttleLogs(browserProject(uuid.New()), uuid.New(), "192.0.2.1", req)
	kept := req.ResourceLogs[0].ScopeLogs[0].LogRecords
	if dropped != 1 || len(kept) != 1002 || kept[999].EventName != "console.log" || kept[1000].EventName != eventSessionStart || kept[1001].EventName != eventException {
		t.Fatalf("dropped=%d kept=%d: important events were discarded, or ordinary logs lost room to them", dropped, len(kept))
	}
}

func ordinaryLogs(n int) *collogspb.ExportLogsServiceRequest {
	records := make([]*logspb.LogRecord, n)
	for i := range records {
		records[i] = eventRecord("console.log", time.Now())
	}
	return eventLogs(nil, records...)
}

func keptLogs(req *collogspb.ExportLogsServiceRequest) []*logspb.LogRecord {
	return req.ResourceLogs[0].ScopeLogs[0].LogRecords
}

// tw-2: an SDK answers an exception by sending it and then the breadcrumbs of the last minutes. Those ordinary
// records can use their whole window up; the exception or session event of a later request must still get in.
func TestThrottleKeepsExceptionAndLifecycleEventsAfterALogFlood(t *testing.T) {
	for _, name := range []string{eventException, eventSessionEnd, eventSessionStart, eventSessionUpdate} {
		t.Run(name, func(t *testing.T) {
			project := uuid.New()
			flood := ordinaryLogs(1200)
			if dropped, review := throttleLogs(browserProject(project), project, "192.0.2.1", flood); dropped != 200 || review == nil || len(keptLogs(flood)) != 1000 {
				t.Fatalf("flood: dropped=%d review=%v kept=%d, want 200 dropped, a review issue and 1000 kept", dropped, review != nil, len(keptLogs(flood)))
			}
			later := eventLogs(nil, eventRecord(name, time.Now()))
			dropped, review := throttleLogs(browserProject(project), project, "192.0.2.1", later)
			if dropped != 0 || review != nil || len(keptLogs(later)) != 1 {
				t.Fatalf("%s after the flood: dropped=%d review=%v kept=%d, want it kept", name, dropped, review != nil, len(keptLogs(later)))
			}
			more := ordinaryLogs(3)
			if dropped, review := throttleLogs(browserProject(project), project, "192.0.2.1", more); dropped != 3 || review != nil || len(keptLogs(more)) != 0 {
				t.Fatalf("ordinary logs after the flood: dropped=%d review=%v kept=%d, want all 3 dropped", dropped, review != nil, len(keptLogs(more)))
			}
		})
	}
}

// tw-2: lifecycle and exception records are capped too, at the size of the ordinary limit and counted apart from
// it; inside a request lifecycle events still come before exceptions, and the first overflow of a window is
// reported once whichever kind overflowed.
func TestThrottleCapsOrdinaryAndPriorityRecordsSeparately(t *testing.T) {
	project := uuid.New()
	first := ordinaryLogs(1000)
	if dropped, review := throttleLogs(browserProject(project), project, "192.0.2.1", first); dropped != 0 || review != nil {
		t.Fatalf("1000 ordinary logs: dropped=%d review=%v", dropped, review != nil)
	}

	records := make([]*logspb.LogRecord, 0, 1506)
	for range 1500 {
		records = append(records, eventRecord(eventException, time.Now()))
	}
	records = append(records, eventRecord(eventSessionEnd, time.Now()))
	for range 5 {
		records = append(records, eventRecord("console.log", time.Now()))
	}
	req := eventLogs(nil, records...)
	dropped, review := throttleLogs(browserProject(project), project, "192.0.2.1", req)
	counts := map[string]int{}
	for _, record := range keptLogs(req) {
		counts[record.EventName]++
	}
	if dropped != 506 || counts[eventSessionEnd] != 1 || counts[eventException] != 999 || counts["console.log"] != 0 {
		t.Fatalf("dropped=%d kept=%v, want 506 dropped and 1 session.end + 999 exceptions kept", dropped, counts)
	}
	if review == nil || review.StackTrace != clientlogs.ReviewMessage || review.Attributes["traceway.logs.dropped"] != "506" {
		t.Fatalf("the overflow must be reported: review=%+v", review)
	}

	again := eventLogs(nil, eventRecord(eventException, time.Now()), eventRecord(eventSessionEnd, time.Now()))
	if dropped, review := throttleLogs(browserProject(project), project, "192.0.2.1", again); dropped != 2 || review != nil || len(keptLogs(again)) != 0 {
		t.Fatalf("past both limits: dropped=%d review=%v kept=%d, want 2 dropped and no second review", dropped, review != nil, len(keptLogs(again)))
	}
}

// tw-2: a window that only ordinary records overflow reads as it always did.
func TestThrottleOfOrdinaryLogsAloneIsUnchanged(t *testing.T) {
	project := uuid.New()
	for _, step := range []struct {
		send, dropped int
		review        bool
	}{{600, 0, false}, {600, 200, true}, {10, 10, false}} {
		req := ordinaryLogs(step.send)
		dropped, review := throttleLogs(browserProject(project), project, "192.0.2.1", req)
		if dropped != step.dropped || (review != nil) != step.review || len(keptLogs(req)) != step.send-step.dropped {
			t.Fatalf("%d ordinary logs: dropped=%d review=%v kept=%d, want %d dropped, review %v", step.send, dropped, review != nil, len(keptLogs(req)), step.dropped, step.review)
		}
		if review != nil && review.Attributes["traceway.logs.limit_30s"] != "1000" {
			t.Fatalf("review=%+v", review)
		}
	}
}

// tw-2, through the endpoint: the exception that follows a breadcrumb flush is stored and the response rejects
// nothing.
func TestExportLogsStoresAnExceptionAfterALogFlood(t *testing.T) {
	dbtest.SetupSQLite(t)
	setFakeStore(t, nil)
	previous := config.Config
	config.Config = &config.Cfg{}
	t.Cleanup(func() { config.Config = previous })
	project, session := uuid.New(), uuid.New()
	now := time.Now().UTC()
	post := func(req *collogspb.ExportLogsServiceRequest) *collogspb.ExportLogsServiceResponse {
		t.Helper()
		payload, err := proto.Marshal(req)
		if err != nil {
			t.Fatal(err)
		}
		recorder := httptest.NewRecorder()
		c, _ := gin.CreateTestContext(recorder)
		c.Request = httptest.NewRequest(http.MethodPost, "/api/otel/v1/logs", bytes.NewReader(payload))
		c.Request.Header.Set("Content-Type", "application/x-protobuf")
		c.Request.RemoteAddr = "192.0.2.77:4321"
		c.Set(middleware.ProjectIdContextKey, project)
		c.Set(middleware.ProjectContextKey, browserProject(project))
		OtelController.ExportLogs(c)
		if recorder.Code != 200 || len(c.Errors) > 0 {
			t.Fatalf("status=%d errors=%v", recorder.Code, c.Errors)
		}
		response := &collogspb.ExportLogsServiceResponse{}
		if err := proto.Unmarshal(recorder.Body.Bytes(), response); err != nil {
			t.Fatal(err)
		}
		return response
	}

	breadcrumbs := make([]*logspb.LogRecord, 1200)
	for i := range breadcrumbs {
		breadcrumbs[i] = eventRecord("console.log", now, strKV(attrSessionId, session.String()))
	}
	if got := post(eventLogs(browserResource(), breadcrumbs...)).GetPartialSuccess().GetRejectedLogRecords(); got != 200 {
		t.Fatalf("breadcrumb flush: rejected=%d, want 200", got)
	}
	exception := eventRecord(eventException, now,
		strKV("exception.type", "TypeError"),
		strKV("exception.message", "x is undefined"),
		strKV("exception.stacktrace", "TypeError: x is undefined\n    at t (https://cdn.example.com/assets/app-4f2a.js:1:11)"),
		strKV(attrSessionId, session.String()),
	)
	if got := post(eventLogs(browserResource(), exception)).GetPartialSuccess().GetRejectedLogRecords(); got != 0 {
		t.Errorf("exception after the flush: rejected=%d, want 0", got)
	}
	issues, err := telemetry.ExceptionStackTraceRepository.FindAllBySessionId(context.Background(), project, session, now)
	if err != nil {
		t.Fatal(err)
	}
	stored := 0
	for _, issue := range issues {
		if strings.HasPrefix(issue.StackTrace, "TypeError: x is undefined") {
			stored++
		}
	}
	if stored != 1 {
		t.Errorf("stored %d of the exception among %d issues of the session, want 1", stored, len(issues))
	}
}
