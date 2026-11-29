package shared

import (
	"sort"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/models"
)

const SessionIdleTimeout = 15 * time.Minute

const SessionMaxSpan = 65 * time.Minute

const sessionEndTolerance = time.Second

type SessionActivity struct {
	LastActivity       *time.Time
	LastActivityInSpan *time.Time
	LastReceived       *time.Time
}

func SessionRecordingWindow(from, to time.Time) (time.Time, time.Time) {
	lower, _ := TraceWindowBounds(from)
	_, upper := TraceWindowBounds(to)
	return lower, upper
}

func ResolveSessionEnd(s *models.Session, activity SessionActivity, now time.Time) {
	s.HasRecording = activity.LastActivity != nil
	limit := s.StartedAt.Add(SessionMaxSpan)
	s.CutoffAt = limit
	if activity.LastActivity == nil {
		if s.EndedAt != nil && s.EndedAt.After(limit) {
			s.EndedAt = &limit
		}
		s.Duration = min(s.Duration, SessionMaxSpan.Nanoseconds())
		return
	}

	last := *activity.LastActivity
	pastLimit := last.After(limit)
	if pastLimit {
		last = s.StartedAt
		if activity.LastActivityInSpan != nil {
			last = *activity.LastActivityInSpan
		}
	}
	if last.Before(s.StartedAt) {
		last = s.StartedAt
	}

	end := last
	if s.EndedAt != nil && s.EndedAt.After(last) && s.EndedAt.Before(last.Add(SessionIdleTimeout)) {
		end = *s.EndedAt
	}
	if end.After(limit) {
		end = limit
	}
	endedByRecord := s.EndedAt != nil && !s.EndedAt.Before(last.Add(-sessionEndTolerance))

	lastReceived := last
	if activity.LastReceived != nil {
		lastReceived = *activity.LastReceived
	}
	idle := now.Sub(lastReceived) >= SessionIdleTimeout || pastLimit

	s.Duration = end.Sub(s.StartedAt).Nanoseconds()
	if pastLimit {
		s.CutoffAt = end
	}
	if endedByRecord || idle {
		s.EndedAt = &end
	} else {
		s.EndedAt = nil
	}
}

func SegmentsWithinSession(segments []models.SessionRecording, cutoff time.Time) []models.SessionRecording {
	kept := segments[:0]
	for _, seg := range segments {
		end := seg.RecordedAt
		if seg.EndedAt != nil {
			end = *seg.EndedAt
		}
		if !end.After(cutoff) {
			kept = append(kept, seg)
		}
	}
	return kept
}

// ExceptionRecordingRowLimit bounds the rows read for one exception's recording.
const ExceptionRecordingRowLimit = 2000

// ExceptionRecordingSegments picks the files of an exception's recording from its rows, given newest first, in the
// order they play. The browser SDK uploads a clip as the segments of the session that fall in its lookback window,
// each tagged with the exception: those are every stored file among the rows in segment order, a segment uploaded
// again counting once. A clip stored on its own (no session) is one file per exception, the newest row's; it is
// what was recorded last, so it follows the session's segments when an exception has both.
func ExceptionRecordingSegments(newestFirst []models.SessionRecording) []models.SessionRecording {
	var segments []models.SessionRecording
	var clip *models.SessionRecording
	seen := make(map[string]bool, len(newestFirst))
	for i, row := range newestFirst {
		if row.SessionId == nil {
			if clip == nil {
				clip = &newestFirst[i]
			}
			continue
		}
		if seen[row.FilePath] {
			continue
		}
		seen[row.FilePath] = true
		segments = append(segments, row)
	}
	sort.SliceStable(segments, func(i, j int) bool {
		if segments[i].SegmentIndex != segments[j].SegmentIndex {
			return segments[i].SegmentIndex < segments[j].SegmentIndex
		}
		return segments[i].FilePath < segments[j].FilePath
	})
	if clip != nil {
		segments = append(segments, *clip)
	}
	return segments
}
