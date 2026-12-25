//go:build !telemetry_ch && !transactional_pg && !telemetry_duckdb

package controllers

import (
	"encoding/json"
	"net/http"
	"testing"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
)

// The filesystem points carry the attributes the hostmetrics receiver sends
// (device, mode, mountpoint, type) and no state, as the Traceway OTel Agent
// reported them in the reproduction of issue #440.
func TestServerRowsReadDiskFromHostmetricsFilesystemPoints(t *testing.T) {
	setupSetupControllerDB(t)
	project := &models.Project{Id: uuid.New(), Name: "infra"}
	now := time.Now().UTC()
	at := now.Add(-time.Minute)

	point := func(server, name string, value float64, tags map[string]string) models.MetricPoint {
		all := map[string]string{"server_name": server, "host.name": server}
		for k, v := range tags {
			all[k] = v
		}
		return models.MetricPoint{ProjectId: project.Id, Name: name, Value: value, Tags: all, RecordedAt: at}
	}
	mount := func(server, device, mode, mountpoint, fsType string, value float64) models.MetricPoint {
		return point(server, models.MetricNameSystemFilesystemUtilization, value, map[string]string{
			"device": device, "mode": mode, "mountpoint": mountpoint, "type": fsType,
		})
	}

	points := []models.MetricPoint{}
	for _, server := range []string{"agent-host", "snap-only-host", "no-mode-host", "no-filesystem-host"} {
		points = append(points, point(server, models.MetricNameSystemCPUUtilization, 0.9, map[string]string{"cpu": "cpu0", "state": "idle"}))
	}
	points = append(points,
		mount("agent-host", "/dev/sda1", "rw", "/", "ext4", 0.55),
		mount("agent-host", "/dev/sda2", "rw", "/boot", "ext4", 0.06),
		mount("agent-host", "/dev/sda3", "rw", "/boot/efi", "vfat", 0.16),
		mount("agent-host", "/dev/loop0", "ro", "/snap/core22/2045", "squashfs", 1),
		mount("snap-only-host", "/dev/loop0", "ro", "/snap/core22/2045", "squashfs", 1),
		mount("snap-only-host", "/dev/loop1", "ro", "/snap/lxd/31333", "squashfs", 0.97),
		point("no-mode-host", models.MetricNameSystemFilesystemUtilization, 0.42, map[string]string{"mountpoint": "/"}),
	)
	if err := telemetry.MetricPointRepository.InsertAsync(t.Context(), points); err != nil {
		t.Fatal(err)
	}

	rows, err := loadProjectServerRows(t.Context(), project, 0, now.Add(-30*time.Minute), now)
	if err != nil {
		t.Fatalf("loadProjectServerRows: %v", err)
	}
	disk := map[string]*float64{}
	for _, row := range rows {
		disk[row.ServerName] = row.DiskPct
	}

	want := map[string]float64{
		"agent-host":     55,
		"snap-only-host": 100,
		"no-mode-host":   42,
	}
	for server, pct := range want {
		got := disk[server]
		if got == nil {
			t.Errorf("%s: Disk is empty, want %v%%", server, pct)
			continue
		}
		if diff := *got - pct; diff > 0.001 || diff < -0.001 {
			t.Errorf("%s: Disk = %v%%, want %v%%", server, *got, pct)
		}
	}
	if got, ok := disk["no-filesystem-host"]; !ok || got != nil {
		t.Errorf("a host without filesystem metrics should have a row and an empty Disk, got present=%v value=%v", ok, got)
	}
}

func TestServersRemembersAServerForSevenDays(t *testing.T) {
	f := setupAgentFixture(t)
	_, _, session := f.member(t, "servers@example.com", "user")
	path := "/api/organizations/" + itoa(f.orgId) + "/overview/servers"
	read := func() (servers []any, hadServers bool) {
		t.Helper()
		rec := f.do(t, session, http.MethodGet, path, nil)
		var response struct {
			Servers    []any
			HadServers bool
		}
		if err := json.Unmarshal(rec.Body.Bytes(), &response); err != nil || rec.Code != http.StatusOK {
			t.Fatalf("servers: %d %s", rec.Code, rec.Body)
		}
		return response.Servers, response.HadServers
	}
	report := func(ago time.Duration) {
		t.Helper()
		if err := telemetry.MetricPointRepository.InsertAsync(t.Context(), []models.MetricPoint{{
			ProjectId: f.project.Id, Name: models.MetricNameSystemCPUUtilization, Value: 0.9,
			Tags: map[string]string{"server_name": "web-1", "state": "idle"}, RecordedAt: time.Now().UTC().Add(-ago),
		}}); err != nil {
			t.Fatal(err)
		}
	}
	for _, step := range []struct {
		ago     time.Duration
		servers int
		had     bool
	}{{8 * 24 * time.Hour, 0, false}, {6 * 24 * time.Hour, 0, true}, {time.Minute, 1, true}} {
		report(step.ago)
		if servers, had := read(); len(servers) != step.servers || had != step.had {
			t.Errorf("after a report %v ago: %d servers, hadServers %v, want %d and %v", step.ago, len(servers), had, step.servers, step.had)
		}
	}
}

func TestSLOPreviewAnswersByHourWhenAsked(t *testing.T) {
	f := setupAgentFixture(t)
	_, _, session := f.member(t, "hourly@example.com", "user")
	path := "/api/slos/preview?projectId=" + f.project.Id.String()
	hour := time.Now().UTC().Truncate(time.Hour).Add(-2 * time.Hour)
	points := []models.MetricPoint{}
	for _, at := range []time.Time{hour.Add(-time.Hour), hour.Add(5 * time.Minute), hour.Add(50 * time.Minute)} {
		points = append(points, models.MetricPoint{ProjectId: f.project.Id, Name: "queue.depth", Value: 1, Tags: map[string]string{}, RecordedAt: at})
	}
	if err := telemetry.MetricPointRepository.InsertAsync(t.Context(), points); err != nil {
		t.Fatal(err)
	}
	body := map[string]any{"sliKind": "metric", "bucketMinutes": 5, "sliConfig": map[string]any{
		"metricName": "queue.depth", "aggregation": "avg", "operator": "lt", "threshold": 5,
	}}
	type preview struct {
		Total  int64
		Hourly []struct {
			Bucket      time.Time
			Good, Total int64
		}
	}
	read := func() (response preview) {
		t.Helper()
		rec := f.do(t, session, http.MethodPost, path, body)
		if err := json.Unmarshal(rec.Body.Bytes(), &response); err != nil || rec.Code != http.StatusOK {
			t.Fatalf("preview: %d %s", rec.Code, rec.Body)
		}
		return response
	}
	if response := read(); response.Total != 3 || response.Hourly != nil {
		t.Fatalf("a preview that did not ask for hours: %+v", response)
	}
	body["hourly"] = true
	hourly := read().Hourly
	if len(hourly) != 2 || !hourly[0].Bucket.Equal(hour.Add(-time.Hour)) || hourly[0].Total != 1 || !hourly[1].Bucket.Equal(hour) || hourly[1].Total != 2 || hourly[1].Good != 2 {
		t.Fatalf("hourly buckets: %+v", hourly)
	}
}
