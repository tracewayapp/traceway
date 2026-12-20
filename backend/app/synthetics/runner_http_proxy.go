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
	"net/url"
)

type hostOverrideTransport struct {
	*http.Transport
	origin *url.URL
	host   string
}

func (t hostOverrideTransport) RoundTrip(req *http.Request) (*http.Response, error) {
	if req.URL.Scheme != t.origin.Scheme || req.URL.Host != t.origin.Host {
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
			req.Body.Close()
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
	transport.DialContext = func(_ context.Context, _, addr string) (net.Conn, error) {
		// The transport detaches its dial context from the probe's deadline.
		return dialProbeTunnel(req.Context(), proxy, addr, auth)
	}
	return transport.RoundTrip(req)
}

func dialProbeTunnel(ctx context.Context, proxy *url.URL, target, auth string) (net.Conn, error) {
	dial := (&net.Dialer{}).DialContext
	defaultPort := "80"
	if proxy.Scheme == "https" {
		dial = (&tls.Dialer{}).DialContext
		defaultPort = "443"
	} else if proxy.Scheme != "http" {
		return nil, fmt.Errorf("unsupported proxy scheme %q for a custom Host header", proxy.Scheme)
	}
	addr := proxy.Host
	if proxy.Port() == "" {
		addr = net.JoinHostPort(proxy.Hostname(), defaultPort)
	}
	conn, err := dial(ctx, "tcp", addr)
	if err != nil {
		return nil, fmt.Errorf("dial proxy: %w", err)
	}
	stop := context.AfterFunc(ctx, func() { conn.Close() })
	defer stop()

	connect := &http.Request{Method: http.MethodConnect, URL: &url.URL{Host: target}}
	if auth != "" {
		connect.Header = http.Header{"Proxy-Authorization": {auth}}
	}
	if err := connect.Write(conn); err != nil {
		conn.Close()
		return nil, fmt.Errorf("send proxy CONNECT: %w", err)
	}
	resp, err := http.ReadResponse(bufio.NewReader(io.LimitReader(conn, 64<<10)), connect)
	if err != nil {
		conn.Close()
		return nil, fmt.Errorf("read proxy CONNECT response: %w", err)
	}
	if resp.StatusCode != http.StatusOK {
		conn.Close()
		return nil, fmt.Errorf("proxy rejected CONNECT to %s for the custom Host header (HTTP %d)", target, resp.StatusCode)
	}
	return conn, nil
}
