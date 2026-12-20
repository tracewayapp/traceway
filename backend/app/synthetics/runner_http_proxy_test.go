package synthetics

import (
	"context"
	"fmt"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
	"time"
)

func TestHTTPProbeProxyKeepsURLDestination(t *testing.T) {
	const target = "origin.example:8080"
	const host = "status.example.com"
	proxy := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodConnect || r.RequestURI != target || r.Host != target {
			t.Errorf("proxy got %s %s, Host %q, want CONNECT %s", r.Method, r.RequestURI, r.Host, target)
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		if r.Header.Get("Authorization") != "" || r.Header.Get("Proxy-Authorization") != "Basic dXNlcjpwYXNz" {
			t.Error("the CONNECT request must carry only proxy credentials")
		}
		conn, buf, err := http.NewResponseController(w).Hijack()
		if err != nil {
			t.Error(err)
			return
		}
		defer conn.Close()
		conn.SetDeadline(time.Now().Add(5 * time.Second))
		fmt.Fprint(conn, "HTTP/1.1 200 Connection Established\r\n\r\n")
		inner, err := http.ReadRequest(buf.Reader)
		if err != nil {
			t.Error(err)
			return
		}
		defer inner.Body.Close()
		if inner.Host != host || inner.RequestURI != "/health?ready=1" || inner.Header.Get("Authorization") != "Bearer monitor" || inner.Header.Get("Proxy-Authorization") != "" {
			t.Errorf("incorrect request inside tunnel: %+v", inner)
		}
		fmt.Fprint(conn, "HTTP/1.1 204 No Content\r\n\r\n")
	}))
	defer proxy.Close()

	proxyURL, err := url.Parse(proxy.URL)
	if err != nil {
		t.Fatal(err)
	}
	proxyURL.User = url.UserPassword("user", "pass")
	req, err := http.NewRequestWithContext(t.Context(), http.MethodGet, "http://"+target+"/health?ready=1", nil)
	if err != nil {
		t.Fatal(err)
	}
	transport := &http.Transport{Proxy: http.ProxyURL(proxyURL), DisableKeepAlives: true}
	client := &http.Client{Transport: hostOverrideTransport{transport, req.URL, host}, Timeout: 5 * time.Second}
	req.Header.Set("Authorization", "Bearer monitor")
	req.Header.Set("Proxy-Authorization", "override")
	resp, err := client.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusNoContent {
		t.Errorf("status = %d, want 204", resp.StatusCode)
	}
}

func TestHTTPProbeProxyRefusal(t *testing.T) {
	proxy := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodConnect || r.RequestURI != "origin.example:80" {
			t.Errorf("proxy got %s %s", r.Method, r.RequestURI)
		}
		w.WriteHeader(http.StatusForbidden)
	}))
	defer proxy.Close()
	p, err := url.Parse(proxy.URL)
	if err != nil {
		t.Fatal(err)
	}
	req, err := http.NewRequestWithContext(t.Context(), http.MethodGet, "http://origin.example/health", nil)
	if err != nil {
		t.Fatal(err)
	}
	transport := &http.Transport{Proxy: http.ProxyURL(p), DisableKeepAlives: true}
	client := &http.Client{Transport: hostOverrideTransport{transport, req.URL, "status.example.com"}, Timeout: 5 * time.Second}
	if _, err := client.Do(req); err == nil || !strings.Contains(err.Error(), "403") {
		t.Fatalf("got %v, want the proxy refusal", err)
	}
}

func TestHTTPProbeCancelsStalledTunnel(t *testing.T) {
	ctx, cancel := context.WithTimeout(t.Context(), 5*time.Second)
	defer cancel()
	proxy := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		cancel()
		select {
		case <-r.Context().Done():
		case <-time.After(2 * time.Second):
			t.Error("CONNECT stayed open after cancellation")
		}
	}))
	defer proxy.Close()
	p, err := url.Parse(proxy.URL)
	if err != nil {
		t.Fatal(err)
	}
	if conn, err := dialProbeTunnel(ctx, p, "origin.example:80", ""); err == nil {
		conn.Close()
		t.Fatal("canceled CONNECT succeeded")
	}
}
