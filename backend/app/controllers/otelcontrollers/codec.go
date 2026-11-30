package otelcontrollers

import (
	"bufio"
	"bytes"
	"compress/gzip"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strings"
	"sync"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/tracewayapp/traceway/backend/v2/app/clientlogs"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	collogspb "go.opentelemetry.io/proto/otlp/collector/logs/v1"
	colmetricspb "go.opentelemetry.io/proto/otlp/collector/metrics/v1"
	colprofilespb "go.opentelemetry.io/proto/otlp/collector/profiles/v1development"
	coltracepb "go.opentelemetry.io/proto/otlp/collector/trace/v1"
	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"
)

const maxBodySize = 10 * 1024 * 1024 // 10MB

var errBodyTooLarge = errors.New("request body exceeds the size limit")

const (
	otlpBodyIdle  = 20 * time.Second
	otlpBodyTotal = 2 * time.Minute
)

// PrefetchBody reads an OTLP body ahead of the ingest gate (middleware.PrefetchIngestBody).
var PrefetchBody = middleware.PrefetchIngestBody(otlpBodyIdle, otlpBodyTotal, maxBodySize)

// PrefetchMetricsBody leaves client projects alone: their bodies are capped at
// clientmetrics.MaxBodyBytes and their gate is sized for slow phones already.
func PrefetchMetricsBody(c *gin.Context) {
	if project, ok := c.Get(middleware.ProjectContextKey); ok {
		if p, ok := project.(*models.Project); ok && clientlogs.IsClient(p) {
			c.Next()
			return
		}
	}
	PrefetchBody(c)
}

// Keep the inflate window and input buffer across exports. Resetting input
// detaches the request even when a header or a compressed member was invalid.
type gzipDecoder struct {
	input bufio.Reader
	gzip.Reader
}

var gzipDecoders = sync.Pool{New: func() any {
	return new(gzipDecoder)
}}

func (d *gzipDecoder) release() {
	d.input.Reset(nil)
	d.Header = gzip.Header{}
	gzipDecoders.Put(d)
}

// readBodyUpTo bounds both the raw and the decompressed body, so gzip cannot raise the limit.
func readBodyUpTo(c *gin.Context, maxBodySize int64, scratch *bytes.Buffer) ([]byte, error) {
	middleware.GuardBodyRead(c, otlpBodyIdle, otlpBodyTotal)
	defer middleware.MeterRawIngestBody(c)()

	compressed := strings.EqualFold(c.GetHeader("Content-Encoding"), "gzip")
	if !compressed {
		if body, ok := middleware.TakePrefetchedIngestBody(c.Request.Body); ok {
			if int64(len(body)) > maxBodySize {
				return nil, errBodyTooLarge
			}
			return body, nil
		}
	}

	raw := http.MaxBytesReader(c.Writer, c.Request.Body, maxBodySize)

	var reader io.Reader = raw
	if compressed {
		gr := gzipDecoders.Get().(*gzipDecoder)
		defer gr.release()
		gr.input.Reset(raw)
		if err := gr.Reset(&gr.input); err != nil {
			if isMaxBytes(err) {
				return nil, errBodyTooLarge
			}
			return nil, fmt.Errorf("failed to create gzip reader: %w", err)
		}
		defer gr.Close()
		reader = gr
	}
	n, err := scratch.ReadFrom(io.LimitReader(reader, maxBodySize+1))
	if err != nil {
		if isMaxBytes(err) {
			return nil, errBodyTooLarge
		}
		return nil, err
	}
	if n > maxBodySize {
		return nil, errBodyTooLarge
	}
	return scratch.Bytes(), nil
}

func isMaxBytes(err error) bool {
	var maxBytesErr *http.MaxBytesError
	return errors.As(err, &maxBytesErr)
}

func writeDecodeError(c *gin.Context, err error) {
	if errors.Is(err, errBodyTooLarge) {
		c.JSON(http.StatusRequestEntityTooLarge, gin.H{"error": err.Error()})
		return
	}
	middleware.RejectIngestBindError(c, err, err.Error())
}

func isProtobuf(c *gin.Context) bool {
	ct := c.GetHeader("Content-Type")
	return strings.Contains(ct, "application/x-protobuf") || strings.Contains(ct, "application/protobuf")
}

const maxRetainedDecodeBuffer = 256 << 10

var decodeBuffers = sync.Pool{New: func() any { return new(bytes.Buffer) }}

// Only the encoded input is scratch space. Decoded messages can outlive the
// request through report hooks, so they must own their fields.
func decodeRequest[T proto.Message](c *gin.Context, maxBytes int64, req T, hexIDs bool) (T, int, error) {
	var zero T
	buf := decodeBuffers.Get().(*bytes.Buffer)
	defer func() {
		if buf.Cap() <= maxRetainedDecodeBuffer {
			buf.Reset()
			decodeBuffers.Put(buf)
		}
	}()

	body, err := readBodyUpTo(c, maxBytes, buf)
	if err != nil {
		return zero, 0, err
	}
	n := len(body)
	if isProtobuf(c) {
		if err := proto.Unmarshal(body, req); err != nil {
			return zero, 0, fmt.Errorf("failed to unmarshal protobuf: %w", err)
		}
	} else {
		if hexIDs {
			body, err = normalizeOTLPJSON(body, req.ProtoReflect().Descriptor())
			if err != nil {
				return zero, 0, fmt.Errorf("failed to decode OTLP JSON: %w", err)
			}
		}
		if err := (protojson.UnmarshalOptions{DiscardUnknown: true}).Unmarshal(body, req); err != nil {
			return zero, 0, fmt.Errorf("failed to unmarshal JSON: %w", err)
		}
	}
	return req, n, nil
}

func decodeTraceRequest(c *gin.Context) (*coltracepb.ExportTraceServiceRequest, int, error) {
	return decodeRequest(c, maxBodySize, &coltracepb.ExportTraceServiceRequest{}, true)
}

func decodeMetricsRequest(c *gin.Context, maxBytes int64) (*colmetricspb.ExportMetricsServiceRequest, int, error) {
	return decodeRequest(c, maxBytes, &colmetricspb.ExportMetricsServiceRequest{}, false)
}

func writeTraceResponse(c *gin.Context, invalidIDs, notStored int64) {
	resp := &coltracepb.ExportTraceServiceResponse{}
	if invalidIDs+notStored > 0 {
		var reasons []string
		if invalidIDs > 0 {
			reasons = append(reasons, fmt.Sprintf("%d spans need valid non-zero trace and span IDs", invalidIDs))
		}
		if notStored > 0 {
			reasons = append(reasons, fmt.Sprintf("%d spans could not be stored", notStored))
		}
		resp.PartialSuccess = &coltracepb.ExportTracePartialSuccess{RejectedSpans: invalidIDs + notStored, ErrorMessage: strings.Join(reasons, "; ")}
	}
	if isProtobuf(c) {
		data, _ := proto.Marshal(resp)
		c.Data(http.StatusOK, "application/x-protobuf", data)
	} else {
		data, _ := protojson.Marshal(resp)
		c.Data(http.StatusOK, "application/json", data)
	}
}

func writeMetricsResponse(c *gin.Context) {
	resp := &colmetricspb.ExportMetricsServiceResponse{}
	if isProtobuf(c) {
		data, _ := proto.Marshal(resp)
		c.Data(http.StatusOK, "application/x-protobuf", data)
	} else {
		data, _ := protojson.Marshal(resp)
		c.Data(http.StatusOK, "application/json", data)
	}
}

func decodeProfilesPayload(c *gin.Context) ([]byte, int, error) {
	if isProtobuf(c) {
		// The profiles decoder takes the bytes themselves after this function returns.
		body, err := readBodyUpTo(c, maxBodySize, new(bytes.Buffer))
		return body, len(body), err
	}
	req, n, err := decodeRequest(c, maxBodySize, &colprofilespb.ExportProfilesServiceRequest{}, false)
	if err != nil {
		return nil, 0, err
	}
	binary, err := proto.Marshal(req)
	if err != nil {
		return nil, 0, fmt.Errorf("failed to re-encode profiles request: %w", err)
	}
	return binary, n, nil
}

func writeProfilesResponse(c *gin.Context) {
	resp := &colprofilespb.ExportProfilesServiceResponse{}
	if isProtobuf(c) {
		data, _ := proto.Marshal(resp)
		c.Data(http.StatusOK, "application/x-protobuf", data)
	} else {
		data, _ := protojson.Marshal(resp)
		c.Data(http.StatusOK, "application/json", data)
	}
}

func decodeLogsRequest(c *gin.Context) (*collogspb.ExportLogsServiceRequest, int, error) {
	return decodeRequest(c, maxBodySize, &collogspb.ExportLogsServiceRequest{}, true)
}

func writeLogsResponse(c *gin.Context, dropped int) {
	resp := &collogspb.ExportLogsServiceResponse{}
	if dropped > 0 {
		resp.PartialSuccess = &collogspb.ExportLogsPartialSuccess{RejectedLogRecords: int64(dropped), ErrorMessage: "Client log rate limit exceeded; excess records discarded"}
	}
	if isProtobuf(c) {
		data, _ := proto.Marshal(resp)
		c.Data(http.StatusOK, "application/x-protobuf", data)
	} else {
		data, _ := protojson.Marshal(resp)
		c.Data(http.StatusOK, "application/json", data)
	}
}
