//go:build telemetry_ch

package clickhouse

import (
	"context"
	"database/sql"
	"github.com/tracewayapp/traceway/backend/v2/app/chdb"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
	"time"

	"github.com/ClickHouse/clickhouse-go/v2/lib/driver"
	"github.com/google/uuid"
)

type sessionRecordingRepository struct{}

func (r *sessionRecordingRepository) InsertAsync(ctx context.Context, recordings []models.SessionRecording) error {
	if len(recordings) == 0 {
		return nil
	}
	return chdb.SendBatch(ctx, "INSERT INTO session_recordings (id, project_id, exception_id, session_id, segment_index, file_path, recorded_at, ended_at)",
		sessionRecordingsPartition, func(batch driver.Batch) error {
			for _, rec := range recordings {
				if err := batch.Append(rec.Id, rec.ProjectId, rec.ExceptionId, rec.SessionId, rec.SegmentIndex, rec.FilePath, rec.RecordedAt, rec.EndedAt); err != nil {
					return err
				}
			}
			return nil
		})
}

// FindByExceptionId returns the files of an exception's recording in the order they play (see
// shared.ExceptionRecordingSegments), or sql.ErrNoRows when it has none.
func (r *sessionRecordingRepository) FindByExceptionId(ctx context.Context, projectId uuid.UUID, exceptionId uuid.UUID) ([]models.SessionRecording, error) {
	rows, err := chdb.Conn.Query(ctx,
		"SELECT id, project_id, exception_id, session_id, segment_index, file_path, recorded_at, ended_at FROM session_recordings WHERE project_id = ? AND exception_id = ? ORDER BY recorded_at DESC LIMIT ?",
		projectId, exceptionId, shared.ExceptionRecordingRowLimit)
	if err != nil {
		return nil, err
	}
	recordings, err := scanSessionRecordings(rows)
	if err != nil {
		return nil, err
	}
	if len(recordings) == 0 {
		return nil, sql.ErrNoRows
	}
	return shared.ExceptionRecordingSegments(recordings), nil
}

// FindBySessionId returns all recording segments for a session ordered by segment_index.
func (r *sessionRecordingRepository) FindBySessionId(ctx context.Context, projectId, sessionId uuid.UUID, startedAt *time.Time) ([]models.SessionRecording, error) {
	query := "SELECT id, project_id, exception_id, session_id, segment_index, file_path, recorded_at, ended_at FROM session_recordings WHERE project_id = ? AND session_id = ?"
	args := []any{projectId, sessionId}
	if startedAt != nil {
		from, to := shared.TraceWindowBounds(*startedAt)
		query += " AND recorded_at >= ? AND recorded_at <= ?"
		args = append(args, from, to)
	}
	query += " ORDER BY segment_index ASC, recorded_at ASC"

	rows, err := chdb.Conn.Query(ctx, query, args...)
	if err != nil {
		return nil, err
	}
	return scanSessionRecordings(rows)
}

func scanSessionRecordings(rows driver.Rows) ([]models.SessionRecording, error) {
	defer rows.Close()

	var recordings []models.SessionRecording
	for rows.Next() {
		var rec models.SessionRecording
		if err := rows.Scan(&rec.Id, &rec.ProjectId, &rec.ExceptionId, &rec.SessionId, &rec.SegmentIndex, &rec.FilePath, &rec.RecordedAt, &rec.EndedAt); err != nil {
			return nil, err
		}
		recordings = append(recordings, rec)
	}
	return recordings, rows.Err()
}

var SessionRecordingRepository = &sessionRecordingRepository{}
