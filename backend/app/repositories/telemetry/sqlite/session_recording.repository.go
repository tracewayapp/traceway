//go:build !telemetry_ch && !telemetry_duckdb

package sqlite

import (
	"context"
	"database/sql"
	"errors"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/sqlitetypes"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/lit/v2"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
)

type sessionRecording struct {
	Id           uuid.UUID               `lit:"id"`
	ProjectId    uuid.UUID               `lit:"project_id"`
	ExceptionId  uuid.UUID               `lit:"exception_id"`
	SessionId    *uuid.UUID              `lit:"session_id"`
	SegmentIndex int32                   `lit:"segment_index"`
	FilePath     string                  `lit:"file_path"`
	RecordedAt   sqlitetypes.SQLiteTime  `lit:"recorded_at"`
	EndedAt      *sqlitetypes.SQLiteTime `lit:"ended_at"`
}

func init() {
	models.ExtensionModelRegistrations = append(models.ExtensionModelRegistrations, func(driver lit.Driver) {
		lit.RegisterModel[sessionRecording](driver)
	})
}

type sessionRecordingRepository struct{}

func (r *sessionRecordingRepository) InsertAsync(ctx context.Context, recordings []models.SessionRecording) error {
	if len(recordings) == 0 {
		return nil
	}

	tx, err := db.TelemetryDB.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()

	for _, rec := range recordings {
		row := sessionRecording{
			Id:           rec.Id,
			ProjectId:    rec.ProjectId,
			ExceptionId:  rec.ExceptionId,
			SessionId:    rec.SessionId,
			SegmentIndex: rec.SegmentIndex,
			FilePath:     rec.FilePath,
			RecordedAt:   sqlitetypes.NewSQLiteTime(rec.RecordedAt),
		}
		if rec.EndedAt != nil {
			t := sqlitetypes.NewSQLiteTime(*rec.EndedAt)
			row.EndedAt = &t
		}
		if err := lit.InsertExistingUuid(tx, &row); err != nil {
			return err
		}
	}

	return tx.Commit()
}

// FindByExceptionId returns the files of an exception's recording in the order they play (see
// shared.ExceptionRecordingSegments), or sql.ErrNoRows when it has none.
func (r *sessionRecordingRepository) FindByExceptionId(ctx context.Context, projectId uuid.UUID, exceptionId uuid.UUID) ([]models.SessionRecording, error) {
	rows, err := lit.SelectNamed[sessionRecording](shared.Traced(ctx, db.TelemetryDB),
		"SELECT id, project_id, exception_id, session_id, segment_index, file_path, recorded_at, ended_at FROM session_recordings WHERE project_id = :project_id AND exception_id = :exception_id ORDER BY recorded_at DESC LIMIT :limit",
		lit.P{"project_id": projectId, "exception_id": exceptionId, "limit": shared.ExceptionRecordingRowLimit})
	if err != nil {
		return nil, err
	}
	if len(rows) == 0 {
		return nil, sql.ErrNoRows
	}
	return shared.ExceptionRecordingSegments(sessionRecordingModels(rows)), nil
}

// FindBySessionId returns all recording segments for a session ordered by segment_index.
func (r *sessionRecordingRepository) FindBySessionId(ctx context.Context, projectId, sessionId uuid.UUID, startedAt *time.Time) ([]models.SessionRecording, error) {
	query := "SELECT id, project_id, exception_id, session_id, segment_index, file_path, recorded_at, ended_at FROM session_recordings WHERE project_id = :project_id AND session_id = :session_id"
	params := lit.P{"project_id": projectId, "session_id": sessionId}
	if startedAt != nil {
		from, to := shared.TraceWindowBounds(*startedAt)
		query += " AND recorded_at >= :from AND recorded_at <= :to"
		params["from"] = sqlitetypes.NewSQLiteTime(from)
		params["to"] = sqlitetypes.NewSQLiteTime(to)
	}
	query += " ORDER BY segment_index ASC, recorded_at ASC"

	rows, err := lit.SelectNamed[sessionRecording](shared.Traced(ctx, db.TelemetryDB), query, params)
	if err != nil {
		return nil, err
	}

	return sessionRecordingModels(rows), nil
}

func sessionRecordingModels(rows []*sessionRecording) []models.SessionRecording {
	out := make([]models.SessionRecording, 0, len(rows))
	for _, row := range rows {
		rec := models.SessionRecording{
			Id:           row.Id,
			ProjectId:    row.ProjectId,
			ExceptionId:  row.ExceptionId,
			SessionId:    row.SessionId,
			SegmentIndex: row.SegmentIndex,
			FilePath:     row.FilePath,
			RecordedAt:   row.RecordedAt.Time,
		}
		if row.EndedAt != nil {
			t := row.EndedAt.Time
			rec.EndedAt = &t
		}
		out = append(out, rec)
	}
	return out
}

// Preserve original error contract: returns sql.ErrNoRows when not found
var _ = errors.Is

var SessionRecordingRepository = &sessionRecordingRepository{}
