//go:build !transactional_pg && !telemetry_ch && !telemetry_duckdb

package controllers

import (
	"context"
	"errors"
	"fmt"
	"io"
	"math"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"strings"
	"testing"
	"testing/iotest"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
	commonpb "go.opentelemetry.io/proto/otlp/common/v1"
	"google.golang.org/grpc"
	"google.golang.org/grpc/codes"
	"google.golang.org/grpc/credentials/insecure"
	"google.golang.org/grpc/metadata"
	"google.golang.org/grpc/status"
	"google.golang.org/protobuf/encoding/protowire"
	"google.golang.org/protobuf/proto"
)

// rawCodec hands the messages through as bytes, so the test reads them with
// protowire as a client generated from Tempo's protos would.
type rawCodec struct{}

func (rawCodec) Marshal(v any) ([]byte, error) { return *v.(*[]byte), nil }
func (rawCodec) Unmarshal(b []byte, v any) error {
	*v.(*[]byte) = append([]byte(nil), b...)
	return nil
}
func (rawCodec) Name() string { return "proto" }

// fields reads a protobuf message into its fields by number, each field's
// values in order.
func fields(t *testing.T, msg []byte) map[protowire.Number][]any {
	t.Helper()
	out := map[protowire.Number][]any{}
	for len(msg) > 0 {
		num, typ, n := protowire.ConsumeTag(msg)
		msg = msg[n:]
		switch typ {
		case protowire.VarintType:
			v, n := protowire.ConsumeVarint(msg)
			out[num], msg = append(out[num], v), msg[n:]
		case protowire.Fixed64Type:
			v, n := protowire.ConsumeFixed64(msg)
			out[num], msg = append(out[num], math.Float64frombits(v)), msg[n:]
		case protowire.BytesType:
			v, n := protowire.ConsumeBytes(msg)
			out[num], msg = append(out[num], v), msg[n:]
		default:
			t.Fatalf("unexpected wire type %d", typ)
		}
	}
	return out
}

func TestTempoGRPC(t *testing.T) {
	router, projectId, now := setupTempoAPI(t)
	auth := func(c *gin.Context) {
		if c.Param("projectId") != projectId.String() {
			c.AbortWithStatusJSON(http.StatusForbidden, gin.H{"error": "Access denied"})
			return
		}
		c.Set(middleware.ProjectIdContextKey, projectId)
	}
	for _, m := range []struct {
		name    string
		handler gin.HandlerFunc
	}{{"Search", TempoAPIController.GRPCSearch}, {"MetricsQueryRange", TempoAPIController.GRPCMetricsQueryRange}, {"MetricsQueryInstant", TempoAPIController.GRPCMetricsQueryInstant}} {
		router.POST(tempoGRPCService+m.name, middleware.GRPCErrors, middleware.ProjectFromHeader, auth, m.handler)
	}
	server := httptest.NewUnstartedServer(router)
	server.Config.Protocols = &http.Protocols{}
	server.Config.Protocols.SetHTTP1(true)
	server.Config.Protocols.SetUnencryptedHTTP2(true)
	server.Start()
	t.Cleanup(server.Close)

	conn, err := grpc.NewClient("passthrough:///"+strings.TrimPrefix(server.URL, "http://"), grpc.WithTransportCredentials(insecure.NewCredentials()))
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = conn.Close() })
	call := func(method string, tenant string, req []byte) ([][]byte, error) {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		if tenant != "" {
			ctx = metadata.AppendToOutgoingContext(ctx, "X-Scope-OrgID", tenant)
		}
		stream, err := conn.NewStream(ctx, &grpc.StreamDesc{ServerStreams: true}, tempoGRPCService+method, grpc.ForceCodec(rawCodec{}))
		if err != nil {
			return nil, err
		}
		if err := stream.SendMsg(&req); err != nil {
			return nil, err
		}
		if err := stream.CloseSend(); err != nil {
			return nil, err
		}
		var out [][]byte
		for {
			var msg []byte
			err := stream.RecvMsg(&msg)
			if errors.Is(err, io.EOF) {
				return out, nil
			}
			if err != nil {
				return out, err
			}
			out = append(out, msg)
		}
	}
	tenant := projectId.String()

	var search []byte
	search = appendUint(search, 4, 2)
	search = appendUint(search, 5, uint64(now.Add(-time.Hour).Unix()))
	search = appendUint(search, 6, uint64(now.Unix()))
	search = appendString(search, 8, `{ status = error }`)
	msgs, err := call("Search", tenant, search)
	if err != nil || len(msgs) != 1 {
		t.Fatalf("search: %d messages, %v", len(msgs), err)
	}
	res := fields(t, msgs[0])
	if len(res[1]) != 2 || len(res[2]) != 1 {
		t.Fatalf("two traces and the metrics: %v", res)
	}
	trace := fields(t, res[1][0].([]byte))
	if string(trace[1][0].([]byte)) != "00000000000000000000000000000011" || string(trace[2][0].([]byte)) != "api" || trace[5][0].(uint64) != 171 {
		t.Errorf("trace %v", trace)
	}
	spanSet := fields(t, trace[7][0].([]byte))
	span := fields(t, spanSet[1][0].([]byte))
	if string(span[2][0].([]byte)) != "SELECT" || spanSet[2][0].(uint64) != 1 {
		t.Errorf("span set %v, span %v", spanSet, span)
	}
	var kv commonpb.KeyValue
	if err := proto.Unmarshal(span[5][len(span[5])-1].([]byte), &kv); err != nil || kv.Key != "service.name" || kv.Value.GetStringValue() != "api" {
		t.Errorf("attribute %v: %v", &kv, err)
	}

	var metrics []byte
	metrics = appendString(metrics, 1, `{ kind = client } | count_over_time() by (status)`)
	metrics = appendUint(metrics, 2, uint64(now.Add(-10*time.Minute).UnixNano()))
	metrics = appendUint(metrics, 3, uint64(now.UnixNano()))
	metrics = appendUint(metrics, 4, uint64(10*time.Minute))
	metrics = appendUint(metrics, 16, 5)
	msgs, err = call("MetricsQueryRange", tenant, metrics)
	if err != nil || len(msgs) != 1 {
		t.Fatalf("metrics: %d messages, %v", len(msgs), err)
	}
	res = fields(t, msgs[0])
	if len(res[1]) != 2 || res[5][0].(uint64) != uint64(10*time.Minute) {
		t.Fatalf("two series and the step: %v", res)
	}
	errors := fields(t, res[1][0].([]byte))
	if err := proto.Unmarshal(errors[1][0].([]byte), &kv); err != nil || kv.Key != "status" || kv.Value.GetStringValue() != "error" {
		t.Errorf("label %v", &kv)
	}
	var counts []float64
	for _, s := range errors[2] {
		sample := fields(t, s.([]byte))
		counts = append(counts, sample[1][0].(float64))
		if ts := int64(sample[2][0].(uint64)); ts%int64(time.Minute/time.Millisecond) != 0 {
			t.Errorf("timestamp %d is not in milliseconds on the minute", ts)
		}
	}
	if len(counts) != 2 || counts[0] != 3 || counts[1] != 2 {
		t.Errorf("error counts %v", counts)
	}
	if len(errors[4]) == 0 {
		t.Error("no exemplars")
	} else {
		exemplar := fields(t, errors[4][0].([]byte))
		if err := proto.Unmarshal(exemplar[1][0].([]byte), &kv); err != nil || kv.Key != "trace:id" || len(kv.Value.GetStringValue()) != 32 {
			t.Errorf("exemplar label %v", &kv)
		}
	}

	if _, err := call("MetricsQueryRange", tenant, appendUint(metrics, 17, 1)); status.Code(err) != codes.InvalidArgument || !strings.Contains(err.Error(), "series") {
		t.Errorf("two groups with maxSeries=1: %v", err)
	}
	if _, err := call("MetricsQueryRange", tenant, appendUint(metrics, 17, 2)); err != nil {
		t.Errorf("two groups with maxSeries=2: %v", err)
	}

	var instant []byte
	instant = appendString(instant, 1, `{ kind = server } | count_over_time()`)
	instant = appendUint(instant, 2, uint64(now.Add(-time.Hour).UnixNano()))
	instant = appendUint(instant, 3, uint64(now.UnixNano()))
	msgs, err = call("MetricsQueryInstant", tenant, instant)
	if err != nil || len(msgs) != 1 {
		t.Fatalf("instant: %d messages, %v", len(msgs), err)
	}
	series := fields(t, fields(t, msgs[0])[1][0].([]byte))
	if series[2][0].(float64) != 20 {
		t.Errorf("instant series %v", series)
	}

	_, err = call("Search", tenant, appendString(nil, 8, `{ .a = }`))
	if s, _ := status.FromError(err); s.Code() != codes.InvalidArgument || !strings.Contains(s.Message(), "parse error") {
		t.Errorf("a bad query: %v", err)
	}
	msgs, err = call("MetricsQueryRange", tenant, appendUint(instant, 18, 1))
	if err != nil || len(msgs) != 1 {
		t.Fatalf("instant evaluation on range RPC: %d messages, %v", len(msgs), err)
	}
	samples := fields(t, fields(t, msgs[0])[1][0].([]byte))[2]
	if len(samples) != 1 || fields(t, samples[0].([]byte))[1][0].(float64) != 20 {
		t.Errorf("expected a single time series sample, got %v", samples)
	}

	_, err = call("Search", "", appendString(nil, 8, `{ }`))
	if s, _ := status.FromError(err); s.Code() != codes.InvalidArgument || !strings.Contains(s.Message(), "X-Scope-OrgID") {
		t.Errorf("without the tenant header: %v", err)
	}
	malformed := appendString(nil, 8, "{}")
	for range 5000 {
		malformed = appendMessage(malformed, 1, nil)
	}
	_, err = call("Search", tenant, malformed)
	if status.Code(err) != codes.InvalidArgument {
		t.Fatalf("invalid tags: %v", err)
	}

	manyTags := appendString(nil, 8, "{}")
	for range maxGRPCTags + 1 {
		manyTags = appendMessage(manyTags, 1, appendString(nil, 1, "a"))
	}
	if _, err := call("Search", tenant, manyTags); status.Code(err) != codes.InvalidArgument {
		t.Fatalf("too many tags with an explicit query: %v", err)
	}

	var large []byte
	large = appendString(large, 1, "{} | count_over_time() by (span:id)")
	large = appendUint(large, 2, uint64(now.Add(-2*time.Hour).UnixNano()))
	large = appendUint(large, 3, uint64(now.UnixNano()))
	large = appendUint(large, 4, uint64(time.Second))
	msgs, err = call("MetricsQueryRange", tenant, large)
	if err != nil || len(msgs) < 2 {
		t.Fatalf("large range: %d messages, %v", len(msgs), err)
	}
	count := 0
	for i, msg := range msgs {
		batch := fields(t, msg)
		if len(msg) > maxGRPCMessage || len(batch[5]) != 1 || len(batch[2]) != 1 {
			t.Fatalf("batch %d: size %d, step or progress missing", i, len(msg))
		}
		progress := fields(t, batch[2][0].([]byte))
		if len(progress[5]) != 1 || (len(progress[4]) == 1) != (i == len(msgs)-1) {
			t.Fatalf("batch %d: unexpected job progress %v", i, progress)
		}
		for _, raw := range batch[1] {
			if n := len(fields(t, raw.([]byte))[2]); n != 7201 {
				t.Fatalf("lost samples: %d", n)
			}
			count++
		}
	}
	if count != 40 {
		t.Fatalf("got %d series", count)
	}

	// Search and instant results can exceed the receive limit even without
	// a sample grid. Use distinct names so each span makes an instant series.
	var rows []models.OtelSpan
	for i := range 9 {
		at := now.Add(-time.Minute)
		rows = append(rows, models.OtelSpan{Span: models.Span{
			ProjectId: projectId, TraceId: fmt.Sprintf("%032x", i+100), SpanId: fmt.Sprintf("%016x", i+100),
			Name:      fmt.Sprintf("large%d", i) + strings.Repeat("x", maxGRPCMessage/8),
			StartTime: at, RecordedAt: at, Duration: time.Second,
		}})
	}
	if _, err := telemetry.OtelSpanRepository.InsertAsync(t.Context(), rows); err != nil {
		t.Fatal(err)
	}
	for method, request := range map[string][]byte{
		"Search":              appendString(nil, 8, `{name =~ "large.*"}`),
		"MetricsQueryInstant": appendString(nil, 1, `{name =~ "large.*"} | count_over_time() by (name)`),
	} {
		batches, err := call(method, tenant, request)
		if err != nil || len(batches) < 2 {
			t.Fatalf("%s: %d batches, %v", method, len(batches), err)
		}
		seen := map[string]bool{}
		for i, b := range batches {
			batch := fields(t, b)
			progress := fields(t, batch[2][0].([]byte))
			if (len(progress[4]) == 1) != (i == len(batches)-1) {
				t.Fatalf("%s: wrong progress %v", method, progress)
			}
			for _, entry := range batch[1] {
				seen[string(fields(t, entry.([]byte))[1][0].([]byte))] = true
			}
		}
		if len(seen) != len(rows) {
			t.Fatalf("%s returned %d distinct results", method, len(seen))
		}
	}
}

func TestTempoReadOnly(t *testing.T) {
	f := setupAgentFixture(t)
	RegisterTempoGRPC(f.engine)
	token := f.pat(t, models.ScopeRead)
	if _, err := db.TelemetryDB.Exec("PRAGMA query_only = ON"); err != nil {
		t.Fatal(err)
	}
	for _, route := range f.engine.Routes() {
		switch {
		case strings.HasPrefix(route.Path, "/api/tempo/"):
			if route.Method != http.MethodGet {
				t.Errorf("unexpected Tempo method %s %s", route.Method, route.Path)
			}
		case strings.HasPrefix(route.Path, "/tempopb."):
			if route.Method != http.MethodPost {
				t.Errorf("unexpected RPC method %s %s", route.Method, route.Path)
			}
			switch route.Path {
			case tempoGRPCService + "Search", tempoGRPCService + "MetricsQueryRange", tempoGRPCService + "MetricsQueryInstant":
			default:
				t.Errorf("unexpected Tempo RPC %s", route.Path)
			}
		}
	}
	for _, path := range []string{
		"/echo", "/status/buildinfo", "/search", "/search/tags", "/v2/search/tags",
		"/search/tag/name/values", "/v2/search/tag/name/values", "/traces/1", "/v2/traces/1",
		"/metrics/query_range", "/metrics/query",
	} {
		query := "{}"
		if strings.HasPrefix(path, "/metrics/") {
			query += " | count_over_time()"
		}
		want := http.StatusOK
		if strings.Contains(path, "/traces/") {
			want = http.StatusNotFound
		}
		status, body := tempoGet(t, f.engine, f.project.Id, path, url.Values{"q": {query}}, "Authorization", "Bearer "+token)
		if status != want {
			t.Errorf("%s: got %d %s, want %d", path, status, body, want)
		}
	}
}

func TestTempoReadTokenProjectAccess(t *testing.T) {
	f := setupAgentFixture(t)
	RegisterTempoGRPC(f.engine)
	token := f.pat(t, models.ScopeRead)
	own, other := f.project.Id.String(), f.otherProject.Id.String()
	for _, tc := range []struct {
		project, query, token string
		wantHTTP, wantGRPC    int
	}{
		{own, other, token, http.StatusOK, grpcOK},
		{other, own, token, http.StatusForbidden, int(codes.PermissionDenied)},
		{own, own, "", http.StatusUnauthorized, int(codes.Unauthenticated)},
	} {
		suffix := "?projectId=" + tc.query
		req := httptest.NewRequest(http.MethodGet, "/api/tempo/"+tc.project+"/api/echo"+suffix, nil)
		req.SetBasicAuth("grafana", tc.token)
		res := httptest.NewRecorder()
		f.engine.ServeHTTP(res, req)
		if res.Code != tc.wantHTTP {
			t.Errorf("Tempo HTTP: status %d, want %d", res.Code, tc.wantHTTP)
		}

		req = httptest.NewRequest(http.MethodPost, tempoGRPCService+"Search"+suffix, strings.NewReader("\x00\x00\x00\x00\x00"))
		req.SetBasicAuth("grafana", tc.token)
		req.Header.Set("X-Scope-OrgID", tc.project)
		req.Header.Set("Content-Type", "application/grpc")
		res = httptest.NewRecorder()
		f.engine.ServeHTTP(&grpcRecorder{ResponseRecorder: res}, req)
		if got := res.Result().Trailer.Get("Grpc-Status"); got != fmt.Sprint(tc.wantGRPC) {
			t.Errorf("Tempo gRPC: status %q, want %d", got, tc.wantGRPC)
		}
	}
	for _, headers := range [][]string{nil, {""}, {own, other}} {
		req := httptest.NewRequest(http.MethodPost, tempoGRPCService+"Search?projectId="+own, strings.NewReader("\x00\x00\x00\x00\x00"))
		req.Header.Set("Authorization", "Bearer "+token)
		for _, project := range headers {
			req.Header.Add("X-Scope-OrgID", project)
		}
		res := httptest.NewRecorder()
		f.engine.ServeHTTP(res, req)
		if got := res.Result().Trailer.Get("Grpc-Status"); got != fmt.Sprint(grpcInvalidArgument) {
			t.Errorf("ambiguous or missing tenant %q: gRPC status %q", headers, got)
		}
	}
}

func TestTempoGRPCReadErrors(t *testing.T) {
	f := setupAgentFixture(t)
	RegisterTempoGRPC(f.engine)
	token := f.pat(t, models.ScopeRead)
	for _, method := range []string{"Search", "MetricsQueryRange", "MetricsQueryInstant"} {
		for _, tc := range []struct {
			body io.Reader
			want int
		}{
			{iotest.ErrReader(middleware.ErrBodyTimedOut), grpcDeadlineExceeded},
			{io.MultiReader(strings.NewReader("\x00\x00\x00\x00\x01"), iotest.ErrReader(middleware.ErrBodyTooSlow)), grpcDeadlineExceeded},
			{strings.NewReader("\x00\x00"), grpcInvalidArgument},
		} {
			req := httptest.NewRequest(http.MethodPost, tempoGRPCService+method, tc.body)
			req.Header.Set("Authorization", "Bearer "+token)
			req.Header.Set("X-Scope-OrgID", f.project.Id.String())
			res := httptest.NewRecorder()
			f.engine.ServeHTTP(res, req)
			if got := res.Result().Trailer.Get("Grpc-Status"); got != fmt.Sprint(tc.want) {
				t.Errorf("%s: got status %q, want %d", method, got, tc.want)
			}
		}
	}
}

type grpcRecorder struct {
	*httptest.ResponseRecorder
	deadline           time.Time
	writeErr, flushErr error
}

func (r *grpcRecorder) SetWriteDeadline(d time.Time) error {
	r.deadline = d
	return nil
}

func (r *grpcRecorder) Write(b []byte) (int, error) {
	if r.writeErr != nil {
		return 0, r.writeErr
	}
	return r.ResponseRecorder.Write(b)
}

func (r *grpcRecorder) FlushError() error {
	r.Flush()
	return r.flushErr
}

func TestTempoGRPCWriteDeadline(t *testing.T) {
	router := gin.New()
	router.POST("/", middleware.GRPCErrors, func(c *gin.Context) {
		if writeGRPCMessage(c, []byte{1}) {
			t.Error("continued after stream write or flush timed out")
		}
	})
	for _, failWrite := range []bool{true, false} {
		res := &grpcRecorder{ResponseRecorder: httptest.NewRecorder()}
		if failWrite {
			res.writeErr = os.ErrDeadlineExceeded
		} else {
			res.flushErr = os.ErrDeadlineExceeded
		}
		before := time.Now()
		router.ServeHTTP(res, httptest.NewRequest(http.MethodPost, "/", nil))
		if !res.deadline.After(before) || res.deadline.After(time.Now().Add(grpcWriteTimeout)) || res.Flushed == failWrite {
			t.Errorf("failWrite=%t: deadline %v, flushed %t", failWrite, res.deadline, res.Flushed)
		}
	}
}
