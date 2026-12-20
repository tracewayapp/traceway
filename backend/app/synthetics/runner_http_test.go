package synthetics

import (
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"

	"github.com/tracewayapp/traceway/backend/v2/app/config"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
)

func runHTTPProbe(t *testing.T, target, settings string) Outcome {
	t.Helper()
	previous := config.Config
	config.Init(&config.Cfg{})
	defer config.Init(previous)

	return executeProbe(t.Context(), &models.SyntheticCheck{
		CheckType:      models.CheckTypeHttp,
		TimeoutSeconds: 5,
		Config:         models.JSONText(fmt.Sprintf(`{"url":%q,"followRedirects":true,%s}`, target, settings)),
	})
}

func TestProbeHttpSendsConfiguredHostHeader(t *testing.T) {
	for _, test := range []struct {
		name, settings, want string
	}{
		{"custom header", `"headers":{"Host":"status.example.com"}`, "status.example.com"},
		{"lowercase", `"headers":{"host":"status.example.com"}`, "status.example.com"},
		{"auth header", `"auth":{"type":"header","headerName":"Host","headerValue":"status.example.com"}`, "status.example.com"},
		{"padded with port", `"headers":{"hOsT":" status.example.com:8443\t"}`, "status.example.com:8443"},
		{"auth wins", `"headers":{"Host":"default.example.com"},"auth":{"type":"header","headerName":"HOST","headerValue":" status.example.com "}`, "status.example.com"},
		{"IPv6", `"headers":{"Host":"[2001:db8::1]:8080"}`, "[2001:db8::1]:8080"},
		{"international name", `"headers":{"Host":"BÜCHER.example:8080"}`, "xn--bcher-kva.example:8080"},
		{"no override", `"headers":{}`, ""},
	} {
		t.Run(test.name, func(t *testing.T) {
			var host string
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				host = r.Host
			}))
			outcome := runHTTPProbe(t, server.URL, test.settings)
			server.Close()
			if outcome.Status != models.CheckResultUp {
				t.Fatalf("status = %s, error = %q", outcome.Status, outcome.ErrorMsg)
			}
			want := test.want
			if want == "" {
				want = server.Listener.Addr().String()
			}
			if host != want {
				t.Errorf("Host = %q, want %q", host, want)
			}
		})
	}
}

func TestProbeHttpRejectsInvalidHost(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		t.Error("sent a request with an invalid Host")
	}))
	defer server.Close()

	for _, settings := range []string{
		`"headers":{"Host":" "}`,
		`"headers":{"Host":"not a host"}`,
		`"headers":{"Host":"bad.example]"}`,
		`"headers":{"Host":"\u3000"}`,
		`"headers":{"Host":"<status.example.com>"}`,
		`"headers":{"Host":"\"status.example.com\""}`,
		`"headers":{"Host":"status.example.com\r\n"}`,
		`"headers":{"Host":"one.example","host":"two.example"}`,
		`"auth":{"type":"header","headerName":"HOST","headerValue":"https://wrong.example/"}`,
	} {
		outcome := runHTTPProbe(t, server.URL, settings)
		if outcome.Status != models.CheckResultDown || !strings.Contains(outcome.ErrorMsg, "Host") {
			t.Errorf("%s: got %+v, want a Host error", settings, outcome)
		}
	}
}

func TestProbeHttpHostOnRedirects(t *testing.T) {
	other := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Host == "status.example.com" {
			t.Error("redirect to another server kept the custom Host")
		}
		w.WriteHeader(http.StatusNoContent)
	}))
	defer other.Close()
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Host != "status.example.com" {
			t.Errorf("Host at %s = %q", r.URL.Path, r.Host)
		}
		if r.URL.Path == "/" {
			http.Redirect(w, r, "/next", http.StatusFound)
			return
		}
		http.Redirect(w, r, strings.TrimPrefix(other.URL, "http:"), http.StatusFound)
	}))
	defer server.Close()

	outcome := runHTTPProbe(t, server.URL, `"headers":{"Host":"status.example.com"}`)
	if outcome.StatusCode != http.StatusNoContent {
		t.Fatalf("did not reach the other server: %+v", outcome)
	}
}

func TestProbeHttpRedirectOrigins(t *testing.T) {
	for _, test := range []struct {
		from, to string
		same     bool
	}{
		{"http://origin.example:80", "http://ORIGIN.example/next", true},
		{"https://origin.example", "https://origin.example:443/next", true},
		{"https://bücher.example", "https://xn--bcher-kva.example/next", true},
		{"https://σ.example", "https://ς.example/next", false},
		{"http://[2001:DB8::1]", "http://[2001:db8:0::1]:80/next", true},
		{"http://[fe80::1%25eth0]", "http://[fe80::1%25ETH0]/next", false},
		{"http://origin.example:8080", "http://origin.example/next", false},
		{"http://origin.example:443", "https://origin.example/next", false},
		{"http://origin.example", "http://other.example/next", false},
	} {
		from, _ := url.Parse(test.from)
		to, _ := url.Parse(test.to)
		if sameHTTPOrigin(from, to) != test.same {
			t.Errorf("%s to %s: want same origin = %v", test.from, test.to, test.same)
		}
	}
}

func TestProbeHttpUsesURLForTLS(t *testing.T) {
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.TLS.ServerName != "localhost" || r.Host != "shop.example" {
			t.Errorf("TLS server name = %q, Host = %q", r.TLS.ServerName, r.Host)
		}
		if r.Header.Get("Authorization") != "Bearer monitor" || r.Header.Get("X-Custom") != "value" {
			t.Error("the Host override changed other headers")
		}
	}))
	defer server.Close()
	target := strings.Replace(server.URL, "127.0.0.1", "localhost", 1)
	outcome := runHTTPProbe(t, target, `"skipTlsVerify":true,"headers":{"Host":"shop.example","X-Custom":"value"},"auth":{"type":"bearer","token":"monitor"}`)
	if outcome.Status != models.CheckResultUp {
		t.Fatalf("probe failed: %+v", outcome)
	}
}
