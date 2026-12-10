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
// (a missing token, a project the caller cannot read). Only error responses are
// held back; a successful one is streamed as written.
func PrometheusErrors(c *gin.Context) {
	w := &prometheusErrorWriter{ResponseWriter: c.Writer}
	c.Writer = w
	// A panic unwinds past the code below; the recovery in front of this
	// middleware must then write its 500 to the real writer, not into the buffer.
	defer func() { c.Writer = w.ResponseWriter }()
	c.Next()
	c.Writer = w.ResponseWriter
	if !w.held {
		return
	}
	body := w.buf.Bytes()
	var envelope struct {
		Status string `json:"status"`
		Error  string `json:"error"`
	}
	if json.Unmarshal(body, &envelope) != nil || envelope.Status != "error" {
		message := envelope.Error
		if message == "" {
			message = http.StatusText(w.status)
		}
		body, _ = json.Marshal(gin.H{"status": "error", "errorType": prometheusErrorType(w.status), "error": message})
		w.ResponseWriter.Header().Set("Content-Type", "application/json; charset=utf-8")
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

type prometheusErrorWriter struct {
	gin.ResponseWriter
	held   bool
	status int
	buf    bytes.Buffer
}

func (w *prometheusErrorWriter) WriteHeader(code int) {
	if code >= http.StatusBadRequest && !w.ResponseWriter.Written() {
		w.held, w.status = true, code
		return
	}
	w.ResponseWriter.WriteHeader(code)
}

func (w *prometheusErrorWriter) WriteHeaderNow() {
	if !w.held {
		w.ResponseWriter.WriteHeaderNow()
	}
}

func (w *prometheusErrorWriter) Write(b []byte) (int, error) {
	if w.held {
		return w.buf.Write(b)
	}
	return w.ResponseWriter.Write(b)
}

func (w *prometheusErrorWriter) WriteString(s string) (int, error) {
	if w.held {
		return w.buf.WriteString(s)
	}
	return w.ResponseWriter.WriteString(s)
}

func (w *prometheusErrorWriter) Status() int {
	if w.held {
		return w.status
	}
	return w.ResponseWriter.Status()
}

func (w *prometheusErrorWriter) Written() bool {
	return w.held || w.ResponseWriter.Written()
}
