package middleware

import (
	"encoding/json"
	"net/http"
	"strconv"
	"strings"

	"github.com/gin-gonic/gin"
)

// GRPCErrors answers every error of a gRPC route as gRPC does: HTTP 200 with
// the status in the grpc-status and grpc-message trailers, so that a client
// such as Grafana shows the reason instead of an unexpected HTTP status. The
// handlers answer that way themselves; this covers the middleware in front of
// them (a missing token, a project the caller cannot read).
func GRPCErrors(c *gin.Context) {
	w := &heldErrorWriter{ResponseWriter: c.Writer}
	c.Writer = w
	defer func() { c.Writer = w.ResponseWriter }()
	c.Next()
	c.Writer = w.ResponseWriter
	if !w.held {
		return
	}
	var envelope struct {
		Error string `json:"error"`
	}
	message := strings.TrimSpace(w.buf.String())
	if json.Unmarshal(w.buf.Bytes(), &envelope) == nil && envelope.Error != "" {
		message = envelope.Error
	}
	if message == "" {
		message = http.StatusText(w.status)
	}
	h := w.Header()
	h.Del("Content-Length")
	h.Set("Content-Type", "application/grpc+proto")
	h.Set(http.TrailerPrefix+"Grpc-Status", strconv.Itoa(grpcCodeOf(w.status)))
	h.Set(http.TrailerPrefix+"Grpc-Message", GRPCPercentEncode(message))
	w.ResponseWriter.WriteHeader(http.StatusOK)
}

// grpcCodeOf maps an HTTP status to the gRPC status code that means the same.
func grpcCodeOf(status int) int {
	switch status {
	case http.StatusBadRequest:
		return 3 // INVALID_ARGUMENT
	case http.StatusUnauthorized:
		return 16 // UNAUTHENTICATED
	case http.StatusForbidden:
		return 7 // PERMISSION_DENIED
	case http.StatusNotFound:
		return 5 // NOT_FOUND
	case http.StatusRequestTimeout, http.StatusGatewayTimeout:
		return 4 // DEADLINE_EXCEEDED
	case http.StatusRequestEntityTooLarge, http.StatusTooManyRequests:
		return 8 // RESOURCE_EXHAUSTED
	case http.StatusServiceUnavailable:
		return 14 // UNAVAILABLE
	}
	return 13 // INTERNAL
}

// GRPCPercentEncode encodes a status message as the gRPC spec asks: printable
// ASCII as it is, every other byte and % percent-encoded.
func GRPCPercentEncode(s string) string {
	var b strings.Builder
	for i := 0; i < len(s); i++ {
		c := s[i]
		if c < ' ' || c > '~' || c == '%' {
			b.WriteString("%" + strings.ToUpper(strconv.FormatInt(int64(c)|0x100, 16)[1:]))
			continue
		}
		b.WriteByte(c)
	}
	return b.String()
}

// ProjectFromHeader names the project of a route without a project in its
// path, such as the gRPC services, which a client calls at the origin root:
// the project is the X-Scope-OrgID header, Tempo's tenant header, which
// Grafana sends from a data source's custom headers.
func ProjectFromHeader(c *gin.Context) {
	// RequireProjectAccess would otherwise fall back to ?projectId=.
	values := c.Request.Header.Values("X-Scope-OrgID")
	if len(values) != 1 || strings.TrimSpace(values[0]) == "" {
		c.AbortWithStatusJSON(http.StatusBadRequest, gin.H{"error": "expected one X-Scope-OrgID header"})
		return
	}
	c.Params = append(c.Params, gin.Param{Key: "projectId", Value: strings.TrimSpace(values[0])})
	c.Next()
}
