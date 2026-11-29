//go:build !telemetry_ch && !transactional_pg && !telemetry_duckdb

package controllers

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"reflect"
	"strings"
	"testing"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
	"github.com/tracewayapp/traceway/backend/v2/app/storage"
)

type exceptionRecordingFixture struct {
	t         *testing.T
	ctx       context.Context
	store     *memStore
	projectId uuid.UUID
	at        time.Time
}

func newExceptionRecordingFixture(t *testing.T) *exceptionRecordingFixture {
	t.Helper()
	setupSetupControllerDB(t)
	store := newMemStore()
	prev := storage.Store
	storage.Store = store
	t.Cleanup(func() { storage.Store = prev })
	return &exceptionRecordingFixture{
		t:         t,
		ctx:       context.Background(),
		store:     store,
		projectId: uuid.New(),
		at:        time.Date(2026, 11, 27, 10, 0, 0, 0, time.UTC),
	}
}

func (f *exceptionRecordingFixture) exception(hash string) uuid.UUID {
	f.t.Helper()
	id := uuid.New()
	err := telemetry.ExceptionStackTraceRepository.InsertAsync(f.ctx, []models.ExceptionStackTrace{{
		Id:            id,
		ProjectId:     f.projectId,
		ExceptionHash: hash,
		StackTrace:    "TypeError: x is undefined",
		RecordedAt:    f.at,
		Attributes:    map[string]string{},
	}})
	if err != nil {
		f.t.Fatalf("insert exception: %v", err)
	}
	return id
}

// A browser segment as the SDK uploads it: it starts from its own Meta and full snapshot.
func (f *exceptionRecordingFixture) rrwebSegment(firstMs int64) string {
	started := time.UnixMilli(firstMs).UTC().Format(time.RFC3339Nano)
	ended := time.UnixMilli(firstMs + 2000).UTC().Format(time.RFC3339Nano)
	return fmt.Sprintf(`{"events":[`+
		`{"type":4,"timestamp":%d,"data":{"href":"https://example.com/","width":800,"height":600}},`+
		`{"type":2,"timestamp":%d,"data":{"node":{"type":0}}},`+
		`{"type":3,"timestamp":%d,"data":{"source":1}}],`+
		`"startedAt":%q,"endedAt":%q}`, firstMs, firstMs+1, firstMs+2000, started, ended)
}

func (f *exceptionRecordingFixture) row(exceptionId uuid.UUID, sessionId *uuid.UUID, index int32, key, body string, recordedAt time.Time) models.SessionRecording {
	f.t.Helper()
	if err := f.store.Write(f.ctx, key, []byte(body)); err != nil {
		f.t.Fatal(err)
	}
	return models.SessionRecording{
		Id:           uuid.New(),
		ProjectId:    f.projectId,
		ExceptionId:  exceptionId,
		SessionId:    sessionId,
		SegmentIndex: index,
		FilePath:     key,
		RecordedAt:   recordedAt,
	}
}

func (f *exceptionRecordingFixture) insert(rows ...models.SessionRecording) {
	f.t.Helper()
	if err := telemetry.SessionRecordingRepository.InsertAsync(f.ctx, rows); err != nil {
		f.t.Fatalf("insert recordings: %v", err)
	}
}

type recordingInResponse struct {
	Events    []json.RawMessage `json:"events"`
	StartedAt *time.Time        `json:"startedAt"`
	EndedAt   *time.Time        `json:"endedAt"`
}

func (r *recordingInResponse) timestamps(t *testing.T) []int64 {
	t.Helper()
	if r == nil {
		return nil
	}
	out := make([]int64, 0, len(r.Events))
	for _, event := range r.Events {
		var head struct {
			Timestamp int64 `json:"timestamp"`
		}
		if err := json.Unmarshal(event, &head); err != nil {
			t.Fatalf("event %s: %v", event, err)
		}
		out = append(out, head.Timestamp)
	}
	return out
}

// The recording the single-exception endpoint answers with.
func (f *exceptionRecordingFixture) byId(exceptionId uuid.UUID) *recordingInResponse {
	f.t.Helper()
	c, recorder := newControllerTestContext(f.t, nil, 0, http.MethodPost, "/exception-stack-traces/by-id/"+exceptionId.String(), "")
	c.Set(middleware.ProjectIdContextKey, f.projectId)
	c.Params = gin.Params{{Key: "exceptionId", Value: exceptionId.String()}}
	ExceptionStackTraceController.FindById(c)
	if recorder.Code != http.StatusOK {
		f.t.Fatalf("FindById: %d %s", recorder.Code, recorder.Body.String())
	}
	var response struct {
		SessionRecording *recordingInResponse `json:"sessionRecording"`
	}
	if err := json.Unmarshal(recorder.Body.Bytes(), &response); err != nil {
		f.t.Fatalf("%v: %s", err, recorder.Body.String())
	}
	return response.SessionRecording
}

// The recording the grouped issue page answers with, for the issue's newest occurrence.
func (f *exceptionRecordingFixture) byHash(hash string) *recordingInResponse {
	f.t.Helper()
	c, recorder := newControllerTestContext(f.t, nil, 0, http.MethodPost, "/exception-stack-traces/"+hash, `{"pagination":{"page":1,"pageSize":10}}`)
	c.Set(middleware.ProjectIdContextKey, f.projectId)
	c.Params = gin.Params{{Key: "hash", Value: hash}}
	ExceptionStackTraceController.FindByHash(c)
	if recorder.Code != http.StatusOK {
		f.t.Fatalf("FindByHash: %d %s", recorder.Code, recorder.Body.String())
	}
	var response struct {
		SessionRecording *recordingInResponse `json:"sessionRecording"`
	}
	if err := json.Unmarshal(recorder.Body.Bytes(), &response); err != nil {
		f.t.Fatalf("%v: %s", err, recorder.Body.String())
	}
	return response.SessionRecording
}

// The browser SDK answers an exception by uploading, in one request, the buffered segments of the lookback window
// and the in-progress one, each a segment of the session tagged with the exception. The issue shows all of them, in
// the order they were recorded, whichever row the store happens to return first.
func TestExceptionRecordingPlaysEverySegmentOfItsClip(t *testing.T) {
	const first, second = int64(1_795_000_000_000), int64(1_795_000_030_000)
	want := []int64{first, first + 1, first + 2000, second, second + 1, second + 2000}

	for _, order := range [][]int32{{4, 5}, {5, 4}} {
		t.Run(fmt.Sprintf("rows stored in order %v", order), func(t *testing.T) {
			f := newExceptionRecordingFixture(t)
			exceptionId := f.exception("hash-two-segments")
			sessionId := uuid.New()
			starts := map[int32]int64{4: first, 5: second}
			var rows []models.SessionRecording
			for _, index := range order {
				key := fmt.Sprintf("recordings/%s/sessions/%s/%d.json", f.projectId, sessionId, index)
				rows = append(rows, f.row(exceptionId, &sessionId, index, key, f.rrwebSegment(starts[index]), f.at))
			}
			// The segment before the lookback window belongs to the session only.
			untagged := fmt.Sprintf("recordings/%s/sessions/%s/3.json", f.projectId, sessionId)
			rows = append(rows, f.row(uuid.Nil, &sessionId, 3, untagged, f.rrwebSegment(first-30_000), f.at))
			f.insert(rows...)

			for name, recording := range map[string]*recordingInResponse{
				"single-exception endpoint": f.byId(exceptionId),
				"grouped issue page":        f.byHash("hash-two-segments"),
			} {
				if recording == nil {
					t.Fatalf("%s: no sessionRecording in the response", name)
				}
				if got := recording.timestamps(t); !reflect.DeepEqual(got, want) {
					t.Errorf("%s: event timestamps = %v, want both segments in order %v", name, got, want)
				}
				if recording.StartedAt == nil || recording.StartedAt.UnixMilli() != first {
					t.Errorf("%s: startedAt = %v, want the first segment's start", name, recording.StartedAt)
				}
				if recording.EndedAt == nil || recording.EndedAt.UnixMilli() != second+2000 {
					t.Errorf("%s: endedAt = %v, want the last segment's end", name, recording.EndedAt)
				}
			}
		})
	}
}

// A browser that switched from buffering to streaming still holds buffered segments: its next exception uploads
// them as segments of the session and the in-progress part as a clip of its own. The clip is what happened last.
func TestExceptionRecordingPlaysItsOwnClipAfterTheSessionSegments(t *testing.T) {
	const first, second = int64(1_795_000_000_000), int64(1_795_000_030_000)
	f := newExceptionRecordingFixture(t)
	exceptionId := f.exception("hash-mixed")
	sessionId := uuid.New()
	f.insert(
		f.row(exceptionId, nil, 0, fmt.Sprintf("recordings/%s/%s.json", f.projectId, exceptionId), f.rrwebSegment(second), f.at),
		f.row(exceptionId, &sessionId, 4, fmt.Sprintf("recordings/%s/sessions/%s/4.json", f.projectId, sessionId), f.rrwebSegment(first), f.at),
	)
	want := []int64{first, first + 1, first + 2000, second, second + 1, second + 2000}
	if got := f.byId(exceptionId).timestamps(t); !reflect.DeepEqual(got, want) {
		t.Errorf("event timestamps = %v, want the session segment then the clip %v", got, want)
	}
}

// A segment that went up twice (a retried request) is one file under its index: it plays once.
func TestExceptionRecordingPlaysAReuploadedSegmentOnce(t *testing.T) {
	const first, second = int64(1_795_000_000_000), int64(1_795_000_030_000)
	f := newExceptionRecordingFixture(t)
	exceptionId := f.exception("hash-retried")
	sessionId := uuid.New()
	key := func(index int32) string {
		return fmt.Sprintf("recordings/%s/sessions/%s/%d.json", f.projectId, sessionId, index)
	}
	f.insert(
		f.row(exceptionId, &sessionId, 4, key(4), f.rrwebSegment(first), f.at),
		f.row(exceptionId, &sessionId, 5, key(5), f.rrwebSegment(second), f.at),
		f.row(exceptionId, &sessionId, 4, key(4), f.rrwebSegment(first), f.at.Add(time.Minute)),
		f.row(exceptionId, &sessionId, 5, key(5), f.rrwebSegment(second), f.at.Add(time.Minute)),
	)
	want := []int64{first, first + 1, first + 2000, second, second + 1, second + 2000}
	if got := f.byId(exceptionId).timestamps(t); !reflect.DeepEqual(got, want) {
		t.Errorf("event timestamps = %v, want each segment once %v", got, want)
	}
}

// The clips that are one file per exception read as before: a standalone clip (streaming, or the legacy report)
// is its newest row's file, and a mobile clip stored as one session segment is that file as the SDK uploaded it.
func TestExceptionRecordingOfOneFileIsThatFile(t *testing.T) {
	f := newExceptionRecordingFixture(t)

	standalone := f.exception("hash-standalone")
	f.insert(
		f.row(standalone, nil, 0, "recordings/old.json", `[{"type":2,"timestamp":1,"data":{"node":{}}},{"type":3,"timestamp":2,"data":{"source":1}}]`, f.at.Add(-time.Hour)),
		f.row(standalone, nil, 0, fmt.Sprintf("recordings/%s/%s.json", f.projectId, standalone), f.rrwebSegment(5000), f.at),
	)
	for name, recording := range map[string]*recordingInResponse{
		"single-exception endpoint": f.byId(standalone),
		"grouped issue page":        f.byHash("hash-standalone"),
	} {
		if got, want := recording.timestamps(t), []int64{5000, 5001, 7000}; !reflect.DeepEqual(got, want) {
			t.Errorf("%s: standalone clip timestamps = %v, want only the newest file %v", name, got, want)
		}
	}

	mobile := f.exception("hash-mobile")
	sessionId := uuid.New()
	clip := `{"type":"flutter_video","data":"AAAA","format":"mp4","fps":10,"durationSeconds":8}`
	f.insert(f.row(mobile, &sessionId, 7, fmt.Sprintf("recordings/%s/sessions/%s/7.json", f.projectId, sessionId),
		`{"events":[`+clip+`],"startedAt":"2026-11-27T10:00:00Z","endedAt":"2026-11-27T10:00:08Z"}`, f.at))
	recording := f.byId(mobile)
	if recording == nil || len(recording.Events) != 1 || string(recording.Events[0]) != clip {
		t.Fatalf("mobile clip = %+v, want the uploaded clip unchanged", recording)
	}
	if recording.StartedAt == nil || !strings.HasPrefix(recording.StartedAt.Format(time.RFC3339), "2026-11-27T10:00:00") {
		t.Errorf("mobile clip startedAt = %v", recording.StartedAt)
	}

	if recording := f.byId(f.exception("hash-no-clip")); recording != nil {
		t.Errorf("an exception without a clip must answer no sessionRecording, got %+v", recording)
	}
}
