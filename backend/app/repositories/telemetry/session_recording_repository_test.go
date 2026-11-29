package telemetry

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"reflect"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
)

func TestSessionRecordingRepository_InsertAndFind(t *testing.T) {
	setupTestDB(t)
	ctx := context.Background()
	projectId := uuid.New()
	exceptionId := uuid.New()
	now := truncateMs(time.Now().UTC())

	rec := makeSessionRecording(projectId, exceptionId, "/recordings/session-1.json", now)

	err := SessionRecordingRepository.InsertAsync(ctx, []models.SessionRecording{rec})
	if err != nil {
		t.Fatalf("InsertAsync failed: %v", err)
	}

	if got, want := exceptionRecordingFiles(t, projectId, exceptionId), []string{"/recordings/session-1.json"}; !reflect.DeepEqual(got, want) {
		t.Errorf("expected files %v, got %v", want, got)
	}
}

func TestSessionRecordingRepository_FindByExceptionId_NotFound(t *testing.T) {
	setupTestDB(t)
	ctx := context.Background()

	_, err := SessionRecordingRepository.FindByExceptionId(ctx, uuid.New(), uuid.New())
	if !errors.Is(err, sql.ErrNoRows) {
		t.Errorf("expected sql.ErrNoRows for unknown exception, got %v", err)
	}
}

// A clip that is not part of a session (a standalone clip, the legacy report) is one file per exception: the newest.
func TestSessionRecordingRepository_ReturnsLatest(t *testing.T) {
	setupTestDB(t)
	ctx := context.Background()
	projectId := uuid.New()
	exceptionId := uuid.New()
	now := truncateMs(time.Now().UTC())

	rec1 := makeSessionRecording(projectId, exceptionId, "/recordings/old.json", now.Add(-time.Hour))
	rec2 := makeSessionRecording(projectId, exceptionId, "/recordings/new.json", now)
	rec3 := makeSessionRecording(projectId, exceptionId, "/recordings/older.json", now.Add(-2*time.Hour))

	err := SessionRecordingRepository.InsertAsync(ctx, []models.SessionRecording{rec1, rec2, rec3})
	if err != nil {
		t.Fatalf("InsertAsync failed: %v", err)
	}

	if got, want := exceptionRecordingFiles(t, projectId, exceptionId), []string{"/recordings/new.json"}; !reflect.DeepEqual(got, want) {
		t.Errorf("expected only the latest recording %v, got %v", want, got)
	}
}

func makeSessionSegment(projectId, exceptionId, sessionId uuid.UUID, index int32, recordedAt time.Time) models.SessionRecording {
	rec := makeSessionRecording(projectId, exceptionId, fmt.Sprintf("recordings/%s/sessions/%s/%d.json", projectId, sessionId, index), recordedAt)
	rec.SessionId = &sessionId
	rec.SegmentIndex = index
	return rec
}

func exceptionRecordingFiles(t *testing.T, projectId, exceptionId uuid.UUID) []string {
	t.Helper()
	segments, err := SessionRecordingRepository.FindByExceptionId(context.Background(), projectId, exceptionId)
	if err != nil {
		t.Fatalf("FindByExceptionId failed: %v", err)
	}
	files := make([]string, 0, len(segments))
	for _, segment := range segments {
		files = append(files, segment.FilePath)
	}
	return files
}

// The browser SDK uploads an exception's clip as several segments of the session in one request, so their rows
// share the exception and (nearly) the time they were stored. The recording is all of them, in segment order.
func TestSessionRecordingRepository_ExceptionSegmentsInIndexOrder(t *testing.T) {
	for _, order := range [][]int32{{4, 5}, {5, 4}} {
		t.Run(fmt.Sprintf("rows stored in order %v", order), func(t *testing.T) {
			setupTestDB(t)
			ctx := context.Background()
			projectId, exceptionId, sessionId := uuid.New(), uuid.New(), uuid.New()
			now := truncateMs(time.Now().UTC())

			rows := []models.SessionRecording{
				makeSessionSegment(projectId, uuid.Nil, sessionId, 3, now),
				makeSessionSegment(projectId, uuid.New(), sessionId, 6, now),
				makeSessionSegment(uuid.New(), exceptionId, sessionId, 9, now),
			}
			for _, index := range order {
				rows = append(rows, makeSessionSegment(projectId, exceptionId, sessionId, index, now))
			}
			if err := SessionRecordingRepository.InsertAsync(ctx, rows); err != nil {
				t.Fatalf("InsertAsync failed: %v", err)
			}

			want := []string{rows[len(rows)-2].FilePath, rows[len(rows)-1].FilePath}
			if order[0] > order[1] {
				want[0], want[1] = want[1], want[0]
			}
			if got := exceptionRecordingFiles(t, projectId, exceptionId); !reflect.DeepEqual(got, want) {
				t.Errorf("exception recording files = %v, want segments 4 and 5 in order %v", got, want)
			}
		})
	}
}

// A segment uploaded again under its index is the same stored file: it is part of the recording once.
func TestSessionRecordingRepository_ExceptionSegmentsOncePerFile(t *testing.T) {
	setupTestDB(t)
	ctx := context.Background()
	projectId, exceptionId, sessionId := uuid.New(), uuid.New(), uuid.New()
	now := truncateMs(time.Now().UTC())

	rows := []models.SessionRecording{
		makeSessionSegment(projectId, exceptionId, sessionId, 5, now.Add(-time.Minute)),
		makeSessionSegment(projectId, exceptionId, sessionId, 4, now.Add(-time.Minute)),
		makeSessionSegment(projectId, exceptionId, sessionId, 4, now),
		makeSessionSegment(projectId, exceptionId, sessionId, 5, now),
	}
	if err := SessionRecordingRepository.InsertAsync(ctx, rows); err != nil {
		t.Fatalf("InsertAsync failed: %v", err)
	}

	want := []string{rows[1].FilePath, rows[0].FilePath}
	if got := exceptionRecordingFiles(t, projectId, exceptionId); !reflect.DeepEqual(got, want) {
		t.Errorf("exception recording files = %v, want each segment once %v", got, want)
	}
}

func TestSessionRecordingRepository_InsertEmpty(t *testing.T) {
	setupTestDB(t)
	ctx := context.Background()

	err := SessionRecordingRepository.InsertAsync(ctx, []models.SessionRecording{})
	if err != nil {
		t.Fatalf("InsertAsync with empty slice should not error: %v", err)
	}
}
