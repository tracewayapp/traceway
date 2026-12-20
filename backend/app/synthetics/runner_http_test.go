//go:build !transactional_pg && !telemetry_ch && !telemetry_duckdb

package synthetics

import (
	"context"
	"net/http"
	"net/http/httptest"
	"testing"

	"github.com/tracewayapp/traceway/backend/v2/app/models"
)

func TestProbeHttpSendsConfiguredHostHeader(t *testing.T) {
	setupSyntheticsDB(t)

	cases := map[string]string{
		"custom header": `"headers":{"Host":"status.example.com"}`,
		"lowercase":     `"headers":{"host":"status.example.com"}`,
		"auth header":   `"auth":{"type":"header","headerName":"Host","headerValue":"status.example.com"}`,
	}
	for name, extra := range cases {
		t.Run(name, func(t *testing.T) {
			var host string
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				host = r.Host
			}))
			defer server.Close()

			outcome := probeHttp(context.Background(), &models.SyntheticCheck{
				CheckType: models.CheckTypeHttp,
				Config:    models.JSONText(httpConfig(server.URL, extra)),
			})

			if outcome.Status != models.CheckResultUp {
				t.Fatalf("status = %s, error = %q", outcome.Status, outcome.ErrorMsg)
			}
			if host != "status.example.com" {
				t.Errorf("Host = %q, want status.example.com", host)
			}
		})
	}
}
