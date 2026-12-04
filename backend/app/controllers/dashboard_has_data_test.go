package controllers

import (
	"context"
	"errors"
	"testing"
	"time"

	"github.com/google/uuid"
)

func stubProjectDataCount(t *testing.T, timeout time.Duration, count func(ctx context.Context, projectId uuid.UUID, start, end time.Time) (bool, error)) {
	t.Helper()
	prevTimeout, prevCount := hasDataTimeout, countProjectData
	hasDataTimeout, countProjectData = timeout, count
	t.Cleanup(func() { hasDataTimeout, countProjectData = prevTimeout, prevCount })
	stubProjectRegisteredAt(t, func(context.Context, uuid.UUID) (time.Time, error) {
		return time.Now().Add(-time.Hour), nil
	})
}

func stubProjectDataCountOnly(t *testing.T, called func()) {
	t.Helper()
	prev := countProjectData
	countProjectData = func(context.Context, uuid.UUID, time.Time, time.Time) (bool, error) {
		called()
		return false, nil
	}
	t.Cleanup(func() { countProjectData = prev })
}

func stubProjectRegisteredAt(t *testing.T, registeredAt func(ctx context.Context, projectId uuid.UUID) (time.Time, error)) {
	t.Helper()
	prev := projectRegisteredAt
	projectRegisteredAt = registeredAt
	t.Cleanup(func() { projectRegisteredAt = prev })
}

// SQLite and DuckDB reads ignore the context, so the deadline must hold even
// when the count does not return, and the count must still finish on its own.
func TestProjectHasDataKeepsItsDeadlineOverAnUncancellableCount(t *testing.T) {
	release := make(chan struct{})
	finished := make(chan struct{})
	stubProjectDataCount(t, 20*time.Millisecond, func(context.Context, uuid.UUID, time.Time, time.Time) (bool, error) {
		defer close(finished)
		<-release
		return false, nil
	})

	answered := make(chan bool, 1)
	go func() { answered <- projectHasData(context.Background(), uuid.New(), time.Now()) }()
	select {
	case hasData := <-answered:
		if !hasData {
			t.Fatal("a count that timed out must not swap the dashboard for the setup guide")
		}
	case <-time.After(5 * time.Second):
		t.Fatal("projectHasData waited for a count past its deadline")
	}

	close(release)
	select {
	case <-finished:
	case <-time.After(5 * time.Second):
		t.Fatal("the abandoned count never finished")
	}
}

func TestProjectHasDataAnswersFromTheCount(t *testing.T) {
	stubProjectDataCount(t, time.Second, func(context.Context, uuid.UUID, time.Time, time.Time) (bool, error) {
		return false, nil
	})
	if projectHasData(context.Background(), uuid.New(), time.Now()) {
		t.Fatal("a project without data must get the setup guide")
	}

	stubProjectDataCount(t, time.Second, func(context.Context, uuid.UUID, time.Time, time.Time) (bool, error) {
		return false, errors.New("telemetry database is locked")
	})
	if !projectHasData(context.Background(), uuid.New(), time.Now()) {
		t.Fatal("a failed count must not swap the dashboard for the setup guide")
	}

	stubProjectDataCount(t, time.Second, func(context.Context, uuid.UUID, time.Time, time.Time) (bool, error) {
		panic("boom")
	})
	started := time.Now()
	if !projectHasData(context.Background(), uuid.New(), time.Now()) || time.Since(started) > 500*time.Millisecond {
		t.Fatal("a panicking count must answer at once, without hiding the dashboard")
	}
}

func TestProjectHasDataNeverReadsTheHistoryOfAnOrganizationPastTheSetupWindow(t *testing.T) {
	now := time.Date(2026, 12, 3, 12, 0, 0, 0, time.UTC)
	stubProjectDataCount(t, time.Second, func(context.Context, uuid.UUID, time.Time, time.Time) (bool, error) {
		t.Error("the history of a project was read although its organization is past the setup window")
		return false, nil
	})
	lookups := 0
	stubProjectRegisteredAt(t, func(context.Context, uuid.UUID) (time.Time, error) {
		lookups++
		return now.Add(-setupGuideWindow - time.Minute), nil
	})
	projectId := uuid.New()
	t.Cleanup(func() { projectsPastSetup.Delete(projectId) })

	for range 3 {
		if !projectHasData(context.Background(), projectId, now) {
			t.Fatal("an organization past the setup window was shown the setup guide")
		}
	}
	if lookups != 1 {
		t.Fatalf("read the organization %d times, want 1: it does not get younger", lookups)
	}
}

func TestProjectHasDataReadsOnlySinceTheOrganizationWasCreated(t *testing.T) {
	now := time.Date(2026, 12, 3, 12, 0, 0, 0, time.UTC)
	registeredAt := now.Add(-setupGuideWindow + time.Minute)
	var start, end time.Time
	stubProjectDataCount(t, time.Second, func(_ context.Context, _ uuid.UUID, from, to time.Time) (bool, error) {
		start, end = from, to
		return false, nil
	})
	stubProjectRegisteredAt(t, func(context.Context, uuid.UUID) (time.Time, error) { return registeredAt, nil })

	if projectHasData(context.Background(), uuid.New(), now) {
		t.Fatal("a new organization without data must get the setup guide")
	}
	if !start.Equal(registeredAt.Add(-setupGuideClockSlack)) || !end.Equal(now) {
		t.Fatalf("read %s to %s, want from the organization's creation (less the clock slack) to now", start, end)
	}
}

func TestProjectHasDataKeepsTheDashboardWhenTheOrganizationCannotBeRead(t *testing.T) {
	stubProjectDataCount(t, time.Second, func(context.Context, uuid.UUID, time.Time, time.Time) (bool, error) {
		t.Error("the history was read without knowing how old the organization is")
		return false, nil
	})
	stubProjectRegisteredAt(t, func(context.Context, uuid.UUID) (time.Time, error) {
		return time.Time{}, errors.New("database is locked")
	})
	if !projectHasData(context.Background(), uuid.New(), time.Now()) {
		t.Fatal("a failed organization read must not swap the dashboard for the setup guide")
	}
}

func TestProjectHasDataRemembersAYesButNotANo(t *testing.T) {
	calls := 0
	answer := false
	stubProjectDataCount(t, time.Second, func(context.Context, uuid.UUID, time.Time, time.Time) (bool, error) {
		calls++
		return answer, nil
	})
	projectId := uuid.New()
	t.Cleanup(func() { projectsPastSetup.Delete(projectId) })

	if projectHasData(context.Background(), projectId, time.Now()) {
		t.Fatal("an empty project was reported as having data")
	}
	answer = true
	for range 3 {
		if !projectHasData(context.Background(), projectId, time.Now()) {
			t.Fatal("a project with data was reported empty")
		}
	}
	if calls != 2 {
		t.Fatalf("counted %d times, want 2: the no is asked again, the yes is remembered", calls)
	}
}
