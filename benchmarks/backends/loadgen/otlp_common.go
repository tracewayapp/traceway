package main

import (
	"bytes"
	"compress/gzip"
	"math/rand"

	commonpb "go.opentelemetry.io/proto/otlp/common/v1"
)

// signalSender abstracts per-signal payload generation. The ingester does the
// HTTP plumbing once and delegates only the signal-specific bits — building the
// protobuf body and parsing the partial-success response — to implementations.
type signalSender interface {
	Name() string
	Path() string
	BuildBody(rng *rand.Rand, batchSize int) ([]byte, error)
	ParseRejected(respBody []byte) int
}

func strAttr(k, v string) *commonpb.KeyValue {
	return &commonpb.KeyValue{Key: k, Value: &commonpb.AnyValue{Value: &commonpb.AnyValue_StringValue{StringValue: v}}}
}

func intAttr(k string, v int64) *commonpb.KeyValue {
	return &commonpb.KeyValue{Key: k, Value: &commonpb.AnyValue{Value: &commonpb.AnyValue_IntValue{IntValue: v}}}
}

func gzipCompress(data []byte) ([]byte, error) {
	var buf bytes.Buffer
	w := gzip.NewWriter(&buf)
	if _, err := w.Write(data); err != nil {
		return nil, err
	}
	if err := w.Close(); err != nil {
		return nil, err
	}
	return buf.Bytes(), nil
}

func randomString(rng *rand.Rand, n int) string {
	const charset = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789 "
	b := make([]byte, n)
	for i := range b {
		b[i] = charset[rng.Intn(len(charset))]
	}
	return string(b)
}
