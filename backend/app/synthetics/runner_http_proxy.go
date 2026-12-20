package synthetics

import (
	"bufio"
	"context"
	"crypto/tls"
	"encoding/base64"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"strings"
)

type hostOverrideTransport struct {
	*http.Transport
	origin *url.URL
	host   string
}

func httpHostname(u *url.URL) string {
	host := u.Hostname()
	if ip, err := netip.ParseAddr(host); err == nil {
		return ip.String()
	}
	if ascii, err := asciiHTTPHostname(host); err == nil {
		return strings.ToLower(ascii)
	}
	return host
}

func httpAddress(u *url.URL) string {
	port := u.Port()
	if port == "" {
		port = "80"
		if u.Scheme == "https" {
			port = "443"
		}
	}
	return net.JoinHostPort(httpHostname(u), port)
}

func sameHTTPOrigin(a, b *url.URL) bool {
	return a.Scheme == b.Scheme && (a.Host == b.Host || httpAddress(a) == httpAddress(b))
}

func (t hostOverrideTransport) RoundTrip(req *http.Request) (*http.Response, error) {
	if req.URL.Host == t.host || !sameHTTPOrigin(req.URL, t.origin) {
		return t.Transport.RoundTrip(req)
	}
	// net/http writes Host from Request.Host. Set it on this hop only so
	// redirects such as //other.example/path cannot inherit the override.
	req = req.Clone(req.Context())
	req.Host = t.host
	if t.Proxy == nil || req.URL.Scheme != "http" {
		return t.Transport.RoundTrip(req)
	}
	proxy, err := t.Proxy(req)
	if err != nil {
		if req.Body != nil {
			_ = req.Body.Close()
		}
		return nil, err
	}
	transport := t.Clone()
	if proxy == nil || proxy.Scheme == "socks5" || proxy.Scheme == "socks5h" {
		transport.Proxy = http.ProxyURL(proxy)
		return transport.RoundTrip(req)
	}

	// net/http also puts req.Host in the absolute URL sent to a forward
	// proxy. Tunnel to the URL address so the override only reaches the site.
	auth := req.Header.Get("Proxy-Authorization")
	req.Header.Del("Proxy-Authorization")
	if proxy.User != nil {
		password, _ := proxy.User.Password()
		auth = "Basic " + base64.StdEncoding.EncodeToString([]byte(proxy.User.Username()+":"+password))
	}
	transport.Proxy = nil
	proxyTLS := transport.TLSClientConfig
	if proxy.Scheme == "https" && proxyTLS != nil {
		// The CONNECT request below speaks HTTP/1.1 to the proxy.
		proxyTLS.ServerName = httpHostname(proxy)
		proxyTLS.NextProtos = []string{"http/1.1"}
	}
	transport.DialContext = func(_ context.Context, _, addr string) (net.Conn, error) {
		// The transport detaches its dial context from the probe's deadline.
		return dialProbeTunnel(req.Context(), proxy, addr, auth, proxyTLS)
	}
	return transport.RoundTrip(req)
}

func dialProbeTunnel(ctx context.Context, proxy *url.URL, target, auth string, proxyTLS *tls.Config) (net.Conn, error) {
	dial := (&net.Dialer{}).DialContext
	if proxy.Scheme == "https" {
		dial = (&tls.Dialer{Config: proxyTLS}).DialContext
	} else if proxy.Scheme != "http" {
		return nil, fmt.Errorf("unsupported proxy scheme %q for a custom Host header", proxy.Scheme)
	}
	conn, err := dial(ctx, "tcp", httpAddress(proxy))
	if err != nil {
		return nil, fmt.Errorf("dial proxy: %w", err)
	}
	closeConn := func() { _ = conn.Close() }
	stop := context.AfterFunc(ctx, closeConn)
	defer stop()

	connect := &http.Request{Method: http.MethodConnect, URL: &url.URL{Host: target}}
	if auth != "" {
		connect.Header = http.Header{"Proxy-Authorization": {auth}}
	}
	if err := connect.Write(conn); err != nil {
		closeConn()
		return nil, fmt.Errorf("send proxy CONNECT: %w", err)
	}
	resp, err := http.ReadResponse(bufio.NewReader(io.LimitReader(conn, 64<<10)), connect)
	if err != nil {
		closeConn()
		return nil, fmt.Errorf("read proxy CONNECT response: %w", err)
	}
	if resp.StatusCode != http.StatusOK {
		closeConn()
		return nil, fmt.Errorf("proxy rejected CONNECT to %s for the custom Host header (HTTP %d)", target, resp.StatusCode)
	}
	return conn, nil
}
