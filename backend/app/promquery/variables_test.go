package promquery

import (
	"strings"
	"testing"
	"time"
)

func TestExpandVariables(t *testing.T) {
	got := ExpandVariables(`x[$__rate_interval] $__interval ${__interval} $__interval_ms $__range $__range_s ${__range_ms} $__rate_interval_ms {a=~"b$"}`, time.Minute, time.Hour)
	want := `x[4m] 1m 1m 60000 1h 3600 3600000 240000 {a=~"b$"}`
	if got != want {
		t.Fatalf("got  %s\nwant %s", got, want)
	}
}

func TestParseDashboardQueryRejectsTemplateVariables(t *testing.T) {
	for _, q := range []string{`up{instance=~"$instance"}`, `up{instance=~"${instance}"}`, `up{instance=~"[[instance]]"}`} {
		if _, err := ParseDashboardQuery(q); err == nil || !strings.Contains(err.Error(), "$instance is not a variable") {
			t.Fatalf("%s: %v", q, err)
		}
	}
	if _, err := ParseDashboardQuery(`rate(x[$__rate_interval]) / $__range_s`); err != nil {
		t.Fatal(err)
	}
}
