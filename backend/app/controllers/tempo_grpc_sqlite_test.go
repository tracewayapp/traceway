//go:build !transactional_pg && !telemetry_ch && !telemetry_duckdb

package controllers

import (
	"context"
	"errors"
	"io"
	"math"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"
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
	_, err = call("Search", "", appendString(nil, 8, `{ }`))
	if s, _ := status.FromError(err); s.Code() != codes.PermissionDenied || s.Message() != "Access denied" {
		t.Errorf("without the tenant header: %v", err)
	}
}
