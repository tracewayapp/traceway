package middleware

import (
	"bytes"
	"encoding/json"
	"net/http"

	"github.com/gin-gonic/gin"
)

// PrometheusErrors answers every error of the Prometheus API in Prometheus' own
// envelope, {"status":"error","errorType":...,"error":...}, so a client such as
// Grafana shows the reason instead of a generic failure. The handlers already
// answer that way; this covers what the middleware in front of them refuses
// (a missing token, a project the caller cannot read).
func PrometheusErrors(c *gin.Context) {
	holdErrors(c, func(status int, body []byte) (string, []byte) {
		var envelope struct {
			Status string `json:"status"`
			Error  string `json:"error"`
		}
		if json.Unmarshal(body, &envelope) == nil && envelope.Status == "error" {
			return "", body
		}
		message := envelope.Error
		if message == "" {
			message = http.StatusText(status)
		}
		body, _ = json.Marshal(gin.H{"status": "error", "errorType": prometheusErrorType(status), "error": message})
		return "application/json; charset=utf-8", body
	})
}

// LokiErrors answers every error of the Loki API as plain text, as Loki does, so
// Grafana shows the reason: the handlers already answer that way, and this turns
// the JSON errors of the middleware in front of them into their message.
func LokiErrors(c *gin.Context) { plainTextErrors(c) }

// TempoErrors answers every error of the Tempo API as plain text, as Tempo does.
func TempoErrors(c *gin.Context) { plainTextErrors(c) }

func plainTextErrors(c *gin.Context) {
	holdErrors(c, func(status int, body []byte) (string, []byte) {
		var envelope struct {
			Error string `json:"error"`
		}
		if json.Unmarshal(body, &envelope) != nil {
			if len(bytes.TrimSpace(body)) > 0 {
				return "", body
			}
		}
		message := envelope.Error
		if message == "" {
			message = http.StatusText(status)
		}
		return "text/plain; charset=utf-8", []byte(message)
	})
}

// holdErrors holds back an error response until the handlers are done and lets
// render rewrite it; render returns an empty content type to keep the body's own.
// A successful response is streamed as written.
func holdErrors(c *gin.Context, render func(status int, body []byte) (string, []byte)) {
	w := &heldErrorWriter{ResponseWriter: c.Writer}
	c.Writer = w
	// A panic unwinds past the code below; the recovery in front of this
	// middleware must then write its 500 to the real writer, not into the buffer.
	defer func() { c.Writer = w.ResponseWriter }()
	c.Next()
	c.Writer = w.ResponseWriter
	if !w.held {
		return
	}
	contentType, body := render(w.status, w.buf.Bytes())
	if contentType != "" {
		w.ResponseWriter.Header().Set("Content-Type", contentType)
	}
	w.ResponseWriter.Header().Del("Content-Length")
	w.ResponseWriter.WriteHeader(w.status)
	_, _ = w.ResponseWriter.Write(body)
}

func prometheusErrorType(status int) string {
	switch {
	case status == http.StatusNotFound:
		return "not_found"
	case status == http.StatusUnauthorized:
		return "unauthorized"
	case status == http.StatusForbidden:
		return "forbidden"
	case status == http.StatusServiceUnavailable:
		return "unavailable"
	case status >= 500:
		return "internal"
	}
	return "bad_data"
}

type heldErrorWriter struct {
	gin.ResponseWriter
	held   bool
	status int
	buf    bytes.Buffer
}

func (w *heldErrorWriter) Unwrap() http.ResponseWriter { return w.ResponseWriter }

func (w *heldErrorWriter) WriteHeader(code int) {
	if code >= http.StatusBadRequest && !w.ResponseWriter.Written() {
		w.held, w.status = true, code
		return
	}
	w.ResponseWriter.WriteHeader(code)
}

func (w *heldErrorWriter) WriteHeaderNow() {
	if !w.held {
		w.ResponseWriter.WriteHeaderNow()
	}
}

func (w *heldErrorWriter) Write(b []byte) (int, error) {
	if w.held {
		return w.buf.Write(b)
	}
	return w.ResponseWriter.Write(b)
}

func (w *heldErrorWriter) WriteString(s string) (int, error) {
	if w.held {
		return w.buf.WriteString(s)
	}
	return w.ResponseWriter.WriteString(s)
}

func (w *heldErrorWriter) Status() int {
	if w.held {
		return w.status
	}
	return w.ResponseWriter.Status()
}

func (w *heldErrorWriter) Written() bool {
	return w.held || w.ResponseWriter.Written()
}
