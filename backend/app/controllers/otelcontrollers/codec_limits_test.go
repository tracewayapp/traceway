package otelcontrollers

import (
	"bytes"
	"compress/gzip"
	"errors"
	"io"
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/gin-gonic/gin"
	collogspb "go.opentelemetry.io/proto/otlp/collector/logs/v1"
	"google.golang.org/protobuf/proto"
)

type countingBody struct {
	r io.Reader
	n int64
}

func (c *countingBody) Read(p []byte) (int, error) {
	n, err := c.r.Read(p)
	c.n += int64(n)
	return n, err
}

func (c *countingBody) Close() error { return nil }

func gzipMembers(t *testing.T, minBytes int) []byte {
	t.Helper()
	var member bytes.Buffer
	zw := gzip.NewWriter(&member)
	if err := zw.Close(); err != nil {
		t.Fatal(err)
	}
	var buf bytes.Buffer
	for buf.Len() < minBytes {
		buf.Write(member.Bytes())
	}
	return buf.Bytes()
}

func readBodyWith(t *testing.T, encoding string, body []byte) ([]byte, error, int64) {
	t.Helper()
	gin.SetMode(gin.TestMode)
	c, _ := gin.CreateTestContext(httptest.NewRecorder())
	c.Request = httptest.NewRequest(http.MethodPost, "/api/otel/v1/traces", nil)
	counter := &countingBody{r: bytes.NewReader(body)}
	c.Request.Body = counter
	if encoding != "" {
		c.Request.Header.Set("Content-Encoding", encoding)
	}
	out, err := readBodyUpTo(c, maxBodySize, new(bytes.Buffer))
	return out, err, counter.n
}

func TestReadBodyCapsRawGzipStream(t *testing.T) {
	body := gzipMembers(t, maxBodySize*4)

	out, err, consumed := readBodyWith(t, "gzip", body)

	if !errors.Is(err, errBodyTooLarge) {
		t.Fatalf("expected errBodyTooLarge, got err=%v out=%d bytes", err, len(out))
	}
	if consumed > maxBodySize+4096 {
		t.Fatalf("read %d raw bytes despite a %d-byte cap", consumed, maxBodySize)
	}
}

func TestReadBodyStillCapsDecompressedSize(t *testing.T) {
	var gz bytes.Buffer
	zw := gzip.NewWriter(&gz)
	if _, err := zw.Write(bytes.Repeat([]byte("A"), maxBodySize*3)); err != nil {
		t.Fatal(err)
	}
	if err := zw.Close(); err != nil {
		t.Fatal(err)
	}

	if _, err, _ := readBodyWith(t, "gzip", gz.Bytes()); !errors.Is(err, errBodyTooLarge) {
		t.Fatalf("expected errBodyTooLarge, got %v", err)
	}
}

func TestReadBodyUpToAfterPrefetch(t *testing.T) {
	gin.SetMode(gin.TestMode)
	for _, tc := range []struct {
		name     string
		limit    int64
		prepare  func(*testing.T, *gin.Context)
		want     string
		tooLarge bool
	}{
		{name: "exact limit", limit: 5, want: "hello"},
		{name: "stricter decoder limit", limit: 4, tooLarge: true},
		{name: "partly consumed", limit: 4, prepare: func(t *testing.T, c *gin.Context) {
			if _, err := io.CopyN(io.Discard, c.Request.Body, 1); err != nil {
				t.Fatal(err)
			}
		}, want: "ello"},
		{name: "body replaced after prefetch", limit: 3, prepare: func(t *testing.T, c *gin.Context) {
			c.Request.Body = io.NopCloser(strings.NewReader("new"))
		}, want: "new"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			r := gin.New()
			r.POST("/logs", PrefetchBody, func(c *gin.Context) {
				if tc.prepare != nil {
					tc.prepare(t, c)
				}
				body, err := readBodyUpTo(c, tc.limit, new(bytes.Buffer))
				if tc.tooLarge {
					if !errors.Is(err, errBodyTooLarge) {
						t.Fatalf("expected size limit, got %v", err)
					}
					return
				}
				if err != nil || string(body) != tc.want {
					t.Fatalf("read %q, %v; want %q", body, err, tc.want)
				}
				if _, err := c.Request.Body.Read(make([]byte, 1)); err != io.EOF {
					t.Fatalf("body still readable: %v", err)
				}
			})
			r.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest(http.MethodPost, "/logs", strings.NewReader("hello")))
		})
	}
}

func TestReadGzipAfterInvalidMember(t *testing.T) {
	gin.SetMode(gin.TestMode)
	member := func(s string) []byte {
		var b bytes.Buffer
		z := gzip.NewWriter(&b)
		if _, err := io.WriteString(z, s); err != nil {
			t.Fatal(err)
		}
		if err := z.Close(); err != nil {
			t.Fatal(err)
		}
		return b.Bytes()
	}
	first, second := member("first"), member("second")
	invalid := bytes.Clone(first)
	invalid[len(invalid)-8] ^= 1
	for _, raw := range [][]byte{[]byte("bad header"), invalid} {
		if _, err, _ := readBodyWith(t, "gzip", raw); err == nil {
			t.Fatal("accepted a corrupt gzip stream")
		}
		if got, err, _ := readBodyWith(t, "gzip", append(bytes.Clone(first), second...)); err != nil || string(got) != "firstsecond" {
			t.Fatalf("valid members returned %q, %v", got, err)
		}
	}
}

func TestConcurrentOTLPDecodesOwnTheirFields(t *testing.T) {
	gin.SetMode(gin.TestMode)
	for worker := range 8 {
		t.Run(strconv.Itoa(worker), func(t *testing.T) {
			t.Parallel()
			var previous []*collogspb.ExportLogsServiceRequest
			for n := range 16 {
				record := eventRecord(t.Name()+strconv.Itoa(n), time.Unix(1700000000, 0))
				record.TraceId = bytes.Repeat([]byte{byte(16*worker + n)}, 16)
				wire, err := proto.Marshal(eventLogs(nil, record))
				if err != nil {
					t.Fatal(err)
				}
				c, _ := gin.CreateTestContext(httptest.NewRecorder())
				c.Request = httptest.NewRequest(http.MethodPost, "/logs", bytes.NewReader(wire))
				c.Request.Header.Set("Content-Type", "application/x-protobuf")
				req, _, err := decodeLogsRequest(c)
				if err != nil {
					t.Fatal(err)
				}
				previous = append(previous, req)
			}
			for i, req := range previous {
				record := req.ResourceLogs[0].ScopeLogs[0].LogRecords[0]
				if record.EventName != t.Name()+strconv.Itoa(i) || !bytes.Equal(record.TraceId, bytes.Repeat([]byte{byte(16*worker + i)}, 16)) {
					t.Fatalf("decode %d changed after its input buffer was released", i)
				}
			}
		})
	}
}
