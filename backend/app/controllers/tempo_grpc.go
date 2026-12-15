package controllers

import (
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"math"
	"net/http"
	"strconv"
	"strings"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"
	"github.com/tracewayapp/traceway/backend/v2/app/tracequery"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
	commonpb "go.opentelemetry.io/proto/otlp/common/v1"
	"google.golang.org/protobuf/encoding/protowire"
	"google.golang.org/protobuf/proto"
)

// Tempo's streaming gRPC service, tempopb.StreamingQuerier, which Grafana's
// Tempo data source calls when streaming is on. gRPC is HTTP/2 with a framing
// of its own: the request and every response message are prefixed by a
// compression flag and a 4-byte length, and the call ends in trailers that
// carry its status. The handlers answer it as gin routes, behind the same
// middleware as the HTTP API. The messages follow Tempo's pkg/tempopb protos
// (Apache-2.0) field for field; attributes are OTLP KeyValues, which the
// tempopb.common.v1 messages are on the wire.
const tempoGRPCService = "/tempopb.StreamingQuerier/"

const (
	maxGRPCMessage   = 4 << 20
	maxGRPCTags      = 1024
	grpcWriteTimeout = 30 * time.Second
)

// gRPC status codes (https://grpc.github.io/grpc/core/md_doc_statuscodes.html).
const (
	grpcOK                = 0
	grpcCanceled          = 1
	grpcInvalidArgument   = 3
	grpcDeadlineExceeded  = 4
	grpcResourceExhausted = 8
	grpcInternal          = 13
)

// RegisterTempoGRPC registers the gRPC methods at the origin root, where a
// gRPC client calls them: Grafana dials the data source's host and drops its
// path, so the project comes from the X-Scope-OrgID header.
func RegisterTempoGRPC(router gin.IRoutes) {
	chain := []gin.HandlerFunc{middleware.GRPCErrors, middleware.BasicAuthToken, middleware.UseAppAuth, middleware.ProjectFromHeader, middleware.RequireProjectAccess}
	router.POST(tempoGRPCService+"Search", append(chain, TempoAPIController.GRPCSearch)...)
	router.POST(tempoGRPCService+"MetricsQueryRange", append(chain, TempoAPIController.GRPCMetricsQueryRange)...)
	router.POST(tempoGRPCService+"MetricsQueryInstant", append(chain, TempoAPIController.GRPCMetricsQueryInstant)...)
}

func readGRPCMessage(c *gin.Context) ([]byte, error) {
	var header [5]byte
	if _, err := io.ReadFull(c.Request.Body, header[:]); err != nil {
		return nil, fmt.Errorf("reading the request message: %w", err)
	}
	if header[0] != 0 {
		return nil, errors.New("compressed request messages are not supported; send them uncompressed")
	}
	n := binary.BigEndian.Uint32(header[1:])
	if n > maxGRPCMessage {
		return nil, fmt.Errorf("the request message is %d bytes; at most %d are accepted", n, maxGRPCMessage)
	}
	msg := make([]byte, n)
	if _, err := io.ReadFull(c.Request.Body, msg); err != nil {
		return nil, fmt.Errorf("reading the request message: %w", err)
	}
	return msg, nil
}

func failGRPCRead(c *gin.Context, err error) {
	if status, message, ok := middleware.BodyReadError(err); ok {
		c.AbortWithStatusJSON(status, gin.H{"error": message})
		return
	}
	finishGRPC(c, grpcInvalidArgument, err.Error())
}

func startGRPC(c *gin.Context) {
	if !c.Writer.Written() {
		c.Header("Content-Type", "application/grpc+proto")
		c.Writer.WriteHeader(http.StatusOK)
		c.Writer.WriteHeaderNow()
	}
}

// Gin's Flush discards the error. Reach net/http's FlushError so a stalled
// stream stops the batch loop even if the frame fit in the write buffer.
func grpcResponseController(w http.ResponseWriter) *http.ResponseController {
	for {
		wrapper, ok := w.(interface{ Unwrap() http.ResponseWriter })
		if !ok {
			return http.NewResponseController(w)
		}
		w = wrapper.Unwrap()
	}
}

func writeGRPCMessage(c *gin.Context, msg []byte) bool {
	if len(msg) > maxGRPCMessage {
		finishGRPC(c, grpcResourceExhausted, "the response exceeds 4 MiB; narrow the query")
		return false
	}
	ctl := grpcResponseController(c.Writer)
	if err := ctl.SetWriteDeadline(time.Now().Add(grpcWriteTimeout)); err != nil {
		failGRPC(c, fmt.Errorf("setting the stream write deadline: %w", err))
		return false
	}
	startGRPC(c)
	frame := make([]byte, 5, 5+len(msg))
	binary.BigEndian.PutUint32(frame[1:], uint32(len(msg)))
	if _, err := c.Writer.Write(append(frame, msg...)); err != nil {
		return false
	}
	return ctl.Flush() == nil
}

// finishGRPC ends the call with a status, in the trailers.
func finishGRPC(c *gin.Context, code int, message string) {
	startGRPC(c)
	c.Writer.Header().Set(http.TrailerPrefix+"Grpc-Status", strconv.Itoa(code))
	if message != "" {
		c.Writer.Header().Set(http.TrailerPrefix+"Grpc-Message", middleware.GRPCPercentEncode(message))
	}
}

// failGRPC ends a call with the status a query error means.
func failGRPC(c *gin.Context, err error) {
	var qerr *tracequery.Error
	code := grpcInternal
	if errors.As(err, &qerr) {
		switch qerr.Type {
		case tracequery.ErrorBadData, tracequery.ErrorExecution:
			code = grpcInvalidArgument
		case tracequery.ErrorTimeout:
			code = grpcDeadlineExceeded
		case tracequery.ErrorCanceled:
			code = grpcCanceled
		}
	}
	if code == grpcInternal {
		_ = c.Error(traceway.NewStackTraceErrorf("tempo gRPC: %w", err))
		err = errors.New("the traces could not be read")
	}
	finishGRPC(c, code, err.Error())
}

// grpcRange reads a request's range: Search sends seconds, the metrics methods
// nanoseconds. A zero start or end takes the default.
func grpcRange(start, end time.Time, defaultRange time.Duration) (time.Time, time.Time, error) {
	if end.IsZero() {
		end = time.Now().UTC()
	}
	if start.IsZero() {
		start = end.Add(-defaultRange)
	}
	if end.Before(start) {
		return time.Time{}, time.Time{}, errors.New("the end must not be before the start")
	}
	return start, end, nil
}

func unixSeconds(s uint64) time.Time {
	if s == 0 {
		return time.Time{}
	}
	return time.Unix(int64(s), 0).UTC()
}

func unixNanos(ns uint64) time.Time {
	if ns == 0 || ns > math.MaxInt64 {
		return time.Time{}
	}
	return time.Unix(0, int64(ns)).UTC()
}

// grpcFields walks a protobuf message's fields.
func grpcFields(msg []byte, fn func(num protowire.Number, typ protowire.Type, v uint64, b []byte)) error {
	for len(msg) > 0 {
		num, typ, n := protowire.ConsumeTag(msg)
		if n < 0 {
			return errors.New("the request message is not valid protobuf")
		}
		msg = msg[n:]
		var v uint64
		var b []byte
		switch typ {
		case protowire.VarintType:
			v, n = protowire.ConsumeVarint(msg)
		case protowire.BytesType:
			b, n = protowire.ConsumeBytes(msg)
		default:
			n = protowire.ConsumeFieldValue(num, typ, msg)
		}
		if n < 0 {
			return errors.New("the request message is not valid protobuf")
		}
		msg = msg[n:]
		fn(num, typ, v, b)
	}
	return nil
}

func (t tempoAPIController) GRPCSearch(c *gin.Context) {
	projectId, ok := lokiProject(c)
	if !ok {
		return
	}
	msg, err := readGRPCMessage(c)
	if err != nil {
		failGRPCRead(c, err)
		return
	}
	// SearchRequest: Tags 1, MinDurationMs 2, MaxDurationMs 3, Limit 4, start 5
	// and end 6 (Unix seconds), Query 8, SpansPerSpanSet 9.
	var query string
	var tags strings.Builder
	var minMs, maxMs, limit, spss, startS, endS uint64
	var tagErr error
	var tagCount int
	err = grpcFields(msg, func(num protowire.Number, typ protowire.Type, v uint64, b []byte) {
		switch num {
		case 1:
			if tagErr != nil {
				return
			}
			tagCount++
			if tagCount > maxGRPCTags {
				tagErr = fmt.Errorf("at most %d tags are accepted", maxGRPCTags)
				return
			}
			if len(b) > tracequery.MaxQueryLength {
				tagErr = errors.New("tags exceed the query length limit")
				return
			}
			var key, value string
			tagErr = grpcFields(b, func(n protowire.Number, _ protowire.Type, _ uint64, s []byte) {
				switch n {
				case 1:
					key = string(s)
				case 2:
					value = string(s)
				}
			})
			if tagErr != nil {
				return
			}
			if key == "" || strings.ContainsAny(key, " =") {
				tagErr = errors.New("invalid tag key")
				return
			}
			quoted := strconv.Quote(value)
			if tags.Len()+len(key)+len(quoted)+2 > tracequery.MaxQueryLength {
				tagErr = errors.New("tags exceed the query length limit")
				return
			}
			tags.WriteString(key)
			tags.WriteByte('=')
			tags.WriteString(quoted)
			tags.WriteByte(' ')
		case 2:
			minMs = v
		case 3:
			maxMs = v
		case 4:
			limit = v
		case 5:
			startS = v
		case 6:
			endS = v
		case 8:
			query = string(b)
		case 9:
			spss = v
		}
	})
	if err = errors.Join(err, tagErr); err != nil {
		finishGRPC(c, grpcInvalidArgument, err.Error())
		return
	}
	if max(startS, endS, minMs, maxMs) > math.MaxUint32 {
		finishGRPC(c, grpcInvalidArgument, "search parameter out of range")
		return
	}
	start, end, err := grpcRange(unixSeconds(startS), unixSeconds(endS), tempoDefaultRange)
	if err != nil {
		finishGRPC(c, grpcInvalidArgument, err.Error())
		return
	}
	text := strings.TrimSpace(query)
	if text == "" {
		if text, err = tracequery.FromTagSearch(strings.TrimSpace(tags.String()), time.Duration(minMs)*time.Millisecond, time.Duration(maxMs)*time.Millisecond); err != nil {
			finishGRPC(c, grpcInvalidArgument, err.Error())
			return
		}
	}
	n := int(min(limit, tracequery.MaxLimit))
	if n == 0 {
		n = tracequery.DefaultLimit
	}
	perSet := int(min(spss, tracequery.MaxSpansPerSet))
	if perSet == 0 {
		perSet = tracequery.DefaultSpansPerSet
	}
	traces, stats, err := runTempoSearch(c.Request.Context(), projectId, text, start, end, n, perSet)
	if err != nil {
		failGRPC(c, err)
		return
	}
	writeTempoBatches(c, traces, stats, 0, encodeTraceSearchMetadata)
}

func (t tempoAPIController) GRPCMetricsQueryRange(c *gin.Context) {
	projectId, ok := lokiProject(c)
	if !ok {
		return
	}
	msg, err := readGRPCMessage(c)
	if err != nil {
		failGRPCRead(c, err)
		return
	}
	// QueryRangeRequest: query 1, start 2, end 3 and step 4 (nanoseconds),
	// exemplars 16, maxSeries 17, instant 18.
	var query string
	var startNs, endNs, stepNs, exemplars, maxSeries uint64
	var instant bool
	err = grpcFields(msg, func(num protowire.Number, typ protowire.Type, v uint64, b []byte) {
		switch num {
		case 1:
			query = string(b)
		case 2:
			startNs = v
		case 3:
			endNs = v
		case 4:
			stepNs = v
		case 16:
			exemplars = v
		case 17:
			maxSeries = v
		case 18:
			instant = v != 0
		}
	})
	if err != nil {
		finishGRPC(c, grpcInvalidArgument, err.Error())
		return
	}
	if max(startNs, endNs) > math.MaxInt64 {
		finishGRPC(c, grpcInvalidArgument, "timestamp outside nanosecond range")
		return
	}
	start, end, err := grpcRange(unixNanos(startNs), unixNanos(endNs), tempoDefaultRange)
	if err != nil {
		finishGRPC(c, grpcInvalidArgument, err.Error())
		return
	}
	step := time.Duration(min(stepNs, math.MaxInt64))
	result, err := runTempoMetrics(c.Request.Context(), projectId, query, start, end, step, int(min(exemplars, tempoMaxExemplars)), int(min(maxSeries, math.MaxInt)), instant)
	if err != nil {
		failGRPC(c, err)
		return
	}
	writeTempoBatches(c, result.Series, result.Stats, result.Step, encodeTimeSeries)
}

func (t tempoAPIController) GRPCMetricsQueryInstant(c *gin.Context) {
	projectId, ok := lokiProject(c)
	if !ok {
		return
	}
	msg, err := readGRPCMessage(c)
	if err != nil {
		failGRPCRead(c, err)
		return
	}
	// QueryInstantRequest: query 1, start 2 and end 3 (nanoseconds).
	var query string
	var startNs, endNs uint64
	err = grpcFields(msg, func(num protowire.Number, typ protowire.Type, v uint64, b []byte) {
		switch num {
		case 1:
			query = string(b)
		case 2:
			startNs = v
		case 3:
			endNs = v
		}
	})
	if err != nil {
		finishGRPC(c, grpcInvalidArgument, err.Error())
		return
	}
	if max(startNs, endNs) > math.MaxInt64 {
		finishGRPC(c, grpcInvalidArgument, "timestamp outside nanosecond range")
		return
	}
	start, end, err := grpcRange(unixNanos(startNs), unixNanos(endNs), tempoDefaultRange)
	if err != nil {
		finishGRPC(c, grpcInvalidArgument, err.Error())
		return
	}
	result, err := runTempoMetrics(c.Request.Context(), projectId, query, start, end, 0, 0, 0, true)
	if err != nil {
		failGRPC(c, err)
		return
	}
	// QueryInstantResponse: series 1 (InstantSeries: labels 1, value 2), metrics 2.
	writeTempoBatches(c, result.Series, result.Stats, 0, encodeInstantSeries)
}

func encodeInstantSeries(s tracequery.Series) []byte {
	var series []byte
	for _, l := range s.Labels {
		series = appendKeyValue(series, 1, l.Key, l.Value)
	}
	return appendDouble(series, 2, s.Samples[len(s.Samples)-1].V)
}

func appendMessage(b []byte, num protowire.Number, msg []byte) []byte {
	b = protowire.AppendTag(b, num, protowire.BytesType)
	return protowire.AppendBytes(b, msg)
}

func appendString(b []byte, num protowire.Number, s string) []byte {
	if s == "" {
		return b
	}
	b = protowire.AppendTag(b, num, protowire.BytesType)
	return protowire.AppendString(b, s)
}

func appendUint(b []byte, num protowire.Number, v uint64) []byte {
	if v == 0 {
		return b
	}
	b = protowire.AppendTag(b, num, protowire.VarintType)
	return protowire.AppendVarint(b, v)
}

func appendDouble(b []byte, num protowire.Number, v float64) []byte {
	b = protowire.AppendTag(b, num, protowire.Fixed64Type)
	return protowire.AppendFixed64(b, math.Float64bits(v))
}

// appendKeyValue writes an attribute as an OTLP KeyValue.
func appendKeyValue(b []byte, num protowire.Number, key string, v tracequery.Value) []byte {
	kv, _ := proto.Marshal(&commonpb.KeyValue{Key: key, Value: v.Proto()})
	return appendMessage(b, num, kv)
}

func parseUint(s string) uint64 {
	v, _ := strconv.ParseUint(s, 10, 64)
	return v
}

// encodeSearchMetrics writes SearchMetrics: inspectedTraces 1, inspectedBytes
// 2, completedJobs 4, totalJobs 5, inspectedSpans 7.
func encodeSearchMetrics(s tracequery.Stats) []byte {
	var b []byte
	b = appendUint(b, 1, uint64(min(s.InspectedTraces, math.MaxUint32)))
	b = appendUint(b, 2, uint64(s.InspectedBytes))
	b = appendUint(b, 4, 1)
	b = appendUint(b, 5, 1)
	return appendUint(b, 7, uint64(s.InspectedSpans))
}

// encodeTraceSearchMetadata writes TraceSearchMetadata: traceID 1,
// rootServiceName 2, rootTraceName 3, startTimeUnixNano 4, durationMs 5,
// spanSet 6, spanSets 7, serviceStats 8 (a map of ServiceStats: spanCount 1,
// errorCount 2).
func encodeTraceSearchMetadata(tr tempoTrace) []byte {
	var b []byte
	b = appendString(b, 1, tr.TraceID)
	b = appendString(b, 2, tr.RootServiceName)
	b = appendString(b, 3, tr.RootTraceName)
	b = appendUint(b, 4, parseUint(tr.StartTimeUnixNano))
	b = appendUint(b, 5, uint64(min(max(tr.DurationMs, 0), math.MaxUint32)))
	if tr.SpanSet != nil {
		b = appendMessage(b, 6, encodeSpanSet(*tr.SpanSet))
	}
	for _, ss := range tr.SpanSets {
		b = appendMessage(b, 7, encodeSpanSet(ss))
	}
	for service, stats := range tr.ServiceStats {
		var value []byte
		value = appendUint(value, 1, uint64(stats.SpanCount))
		value = appendUint(value, 2, uint64(stats.ErrorCount))
		var entry []byte
		entry = protowire.AppendTag(entry, 1, protowire.BytesType)
		entry = protowire.AppendString(entry, service)
		entry = appendMessage(entry, 2, value)
		b = appendMessage(b, 8, entry)
	}
	return b
}

// encodeSpanSet writes SpanSet: spans 1, matched 2, attributes 3; and each
// Span: spanID 1, name 2, startTimeUnixNano 3, durationNanos 4, attributes 5.
func encodeSpanSet(ss tempoSpanSet) []byte {
	var b []byte
	for _, s := range ss.Spans {
		var span []byte
		span = appendString(span, 1, s.SpanID)
		span = appendString(span, 2, s.Name)
		span = appendUint(span, 3, parseUint(s.StartTimeUnixNano))
		span = appendUint(span, 4, parseUint(s.DurationNanos))
		for _, kv := range s.Attributes {
			span = appendKeyValue(span, 5, kv.Key, kv.raw)
		}
		b = appendMessage(b, 1, span)
	}
	b = appendUint(b, 2, uint64(ss.Matched))
	for _, kv := range ss.Attributes {
		b = appendKeyValue(b, 3, kv.Key, kv.raw)
	}
	return b
}

// encodeTimeSeries writes TimeSeries: labels 1, samples 2 (Sample: value 1,
// timestamp_ms 2), exemplars 4 (Exemplar: labels 1, value 2, timestamp_ms 3).
func encodeTimeSeries(s tracequery.Series) []byte {
	var b []byte
	for _, l := range s.Labels {
		b = appendKeyValue(b, 1, l.Key, l.Value)
	}
	for _, sample := range s.Samples {
		var m []byte
		m = appendDouble(m, 1, sample.V)
		m = protowire.AppendTag(m, 2, protowire.VarintType)
		m = protowire.AppendVarint(m, uint64(sample.T.UnixMilli()))
		b = appendMessage(b, 2, m)
	}
	for _, e := range s.Exemplars {
		var m []byte
		for _, kv := range tempoExemplarLabels(e) {
			m = appendKeyValue(m, 1, kv.Key, kv.raw)
		}
		m = appendDouble(m, 2, e.V)
		m = protowire.AppendTag(m, 3, protowire.VarintType)
		m = protowire.AppendVarint(m, uint64(e.T.UnixMilli()))
		b = appendMessage(b, 4, m)
	}
	return b
}

// All three responses repeat their results in field 1 and carry job progress
// in field 2. Keep each trace or series intact and mark only the last batch done.
func writeTempoBatches[T any](c *gin.Context, results []T, stats tracequery.Stats, step time.Duration, encode func(T) []byte) {
	progress := appendMessage(nil, 2, appendUint(nil, 5, 1))
	progress = appendUint(progress, 5, uint64(step))
	tail := appendMessage(nil, 2, encodeSearchMetrics(stats))
	tail = appendUint(tail, 5, uint64(step))
	var out []byte
	for _, item := range results {
		if c.Request.Context().Err() != nil {
			return
		}
		encoded := encode(item)
		size := protowire.SizeTag(1) + protowire.SizeBytes(len(encoded))
		if size+len(tail) > maxGRPCMessage {
			finishGRPC(c, grpcResourceExhausted, "one trace or series exceeds 4 MiB; select fewer attributes or spans")
			return
		}
		if len(out)+size+len(tail) > maxGRPCMessage {
			if !writeGRPCMessage(c, append(out, progress...)) {
				return
			}
			out = out[:0]
		}
		out = appendMessage(out, 1, encoded)
	}
	if writeGRPCMessage(c, append(out, tail...)) {
		finishGRPC(c, grpcOK, "")
	}
}
