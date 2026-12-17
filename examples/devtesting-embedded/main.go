package main

import (
	"bytes"
	"context"
	"embed"
	"errors"
	"fmt"
	"io/fs"
	"math/rand/v2"
	"mime"
	"net/http"
	"os"
	"path"
	"strconv"
	"strings"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/google/uuid"
	"github.com/joho/godotenv"
	"go.opentelemetry.io/contrib/instrumentation/github.com/gin-gonic/gin/otelgin"
	"go.opentelemetry.io/otel/attribute"
	"go.opentelemetry.io/otel/codes"
	"go.opentelemetry.io/otel/exporters/otlp/otlplog/otlploghttp"
	"go.opentelemetry.io/otel/exporters/otlp/otlptrace/otlptracehttp"
	otellog "go.opentelemetry.io/otel/log"
	"go.opentelemetry.io/otel/propagation"
	sdklog "go.opentelemetry.io/otel/sdk/log"
	"go.opentelemetry.io/otel/sdk/resource"
	sdktrace "go.opentelemetry.io/otel/sdk/trace"
	semconv "go.opentelemetry.io/otel/semconv/v1.26.0"
	"go.opentelemetry.io/otel/trace"

	tracewaybackend "github.com/tracewayapp/traceway/backend/v2"
)

//go:embed index.html
var indexHTML []byte

//go:embed cdn.html
var cdnHTML []byte

//go:embed chat.html
var chatHTML []byte

//go:embed static/*
var staticFS embed.FS

const (
	backendToken       = "backend-dev-token"
	frontendToken      = "frontend-dev-token"
	shopToken          = "shop-dev-token"
	monitoringToken    = "monitoring-dev-token"
	flutterToken       = "flutter-dev-token"
	flutterUploadToken = "flutter-upload-token"
	iosToken           = "ios-dev-token"
	iosUploadToken     = "ios-upload-token"
	androidToken       = "android-dev-token"
	androidUploadToken = "android-upload-token"

	backendServiceName = "backend-service"
	workerServiceName  = "worker-service"

	// defaultTracewayHost is where the pages and the bundled jQuery SDK send their reports; served copies name
	// the configured Traceway port instead.
	defaultTracewayHost = "localhost:8082"
)

// envPort reads a port from the environment. Running a second instance next to one on the default ports (an e2e run
// with its own storage, say) only needs other ports.
func envPort(name string, fallback int) int {
	raw := os.Getenv(name)
	if raw == "" {
		return fallback
	}
	port, err := strconv.Atoi(raw)
	if err != nil || port <= 0 || port > 65535 {
		panic(fmt.Errorf("%s=%q is not a port", name, raw))
	}
	return port
}

var (
	appPort      = envPort("DEVTESTING_APP_PORT", 8080)
	tracewayPort = envPort("DEVTESTING_TRACEWAY_PORT", 8082)
	tracewayHost = fmt.Sprintf("localhost:%d", tracewayPort)
)

// withTracewayHost points a served page or script at the configured Traceway port.
func withTracewayHost(content []byte) []byte {
	if tracewayHost == defaultTracewayHost {
		return content
	}
	return bytes.ReplaceAll(content, []byte(defaultTracewayHost), []byte(tracewayHost))
}

type otelService struct {
	name string
	tp   *sdktrace.TracerProvider
	lp   *sdklog.LoggerProvider
	tr   trace.Tracer
	lg   otellog.Logger
}

func (s *otelService) shutdown(ctx context.Context) {
	_ = s.tp.Shutdown(ctx)
	_ = s.lp.Shutdown(ctx)
}

func initOtelService(ctx context.Context, serviceName, token string, extraResourceAttrs ...attribute.KeyValue) (*otelService, error) {
	headers := map[string]string{"Authorization": "Bearer " + token}

	traceExporter, err := otlptracehttp.New(ctx,
		otlptracehttp.WithEndpoint(tracewayHost),
		otlptracehttp.WithInsecure(),
		otlptracehttp.WithURLPath("/api/otel/v1/traces"),
		otlptracehttp.WithHeaders(headers),
	)
	if err != nil {
		return nil, fmt.Errorf("%s trace exporter: %w", serviceName, err)
	}

	logExporter, err := otlploghttp.New(ctx,
		otlploghttp.WithEndpoint(tracewayHost),
		otlploghttp.WithInsecure(),
		otlploghttp.WithURLPath("/api/otel/v1/logs"),
		otlploghttp.WithHeaders(headers),
	)
	if err != nil {
		return nil, fmt.Errorf("%s log exporter: %w", serviceName, err)
	}

	res, err := resource.New(ctx,
		resource.WithAttributes(append([]attribute.KeyValue{semconv.ServiceName(serviceName)}, extraResourceAttrs...)...),
	)
	if err != nil {
		return nil, fmt.Errorf("%s resource: %w", serviceName, err)
	}

	tp := sdktrace.NewTracerProvider(
		sdktrace.WithBatcher(traceExporter, sdktrace.WithBatchTimeout(2*time.Second)),
		sdktrace.WithResource(res),
	)

	lp := sdklog.NewLoggerProvider(
		sdklog.WithProcessor(sdklog.NewBatchProcessor(logExporter, sdklog.WithExportInterval(2*time.Second))),
		sdklog.WithResource(res),
	)

	return &otelService{
		name: serviceName,
		tp:   tp,
		lp:   lp,
		tr:   tp.Tracer(serviceName),
		lg:   lp.Logger(serviceName),
	}, nil
}

func (s *otelService) log(ctx context.Context, sev otellog.Severity, sevText, body string, attrs ...attribute.KeyValue) {
	rec := otellog.Record{}
	now := time.Now()
	rec.SetTimestamp(now)
	rec.SetObservedTimestamp(now)
	rec.SetSeverity(sev)
	rec.SetSeverityText(sevText)
	rec.SetBody(attribute.StringValue(body))
	if len(attrs) > 0 {
		rec.AddAttributes(attrs...)
	}
	s.lg.Emit(ctx, rec)
}

func main() {
	// ORCAROUTER_API_KEY / ORCAROUTER_MODEL (or CHEAPER_INFERENCE_API_KEY /
	// CHEAPER_INFERENCE_MODEL, UBERLLM_API_KEY / UBERLLM_MODEL,
	// WORLDROUTER_API_KEY / WORLDROUTER_MODEL, NODECODE_API_KEY /
	// NODECODE_MODEL, ATLARA_API_KEY / ATLARA_MODEL, ATLASCLOUD_API_KEY /
	// ATLASCLOUD_MODEL, HOPSCOTCH_API_KEY / HOPSCOTCH_MODEL, or OPENROUTER_API_KEY /
	// OPENROUTER_MODEL) for the AI chat live in .env.
	_ = godotenv.Load()

	if err := os.MkdirAll("storage", 0o755); err != nil {
		panic(fmt.Errorf("create storage directory: %w", err))
	}

	go tracewaybackend.Run(
		tracewaybackend.WithSQLitePath("./storage/traceway.db"),
		tracewaybackend.WithPort(tracewayPort),
		tracewaybackend.WithDefaultUser("admin@localhost.com", "admin"),
		tracewaybackend.WithDefaultProject("Backend API", "opentelemetry", backendToken),
		tracewaybackend.WithDefaultProject("jQuery Frontend", "jquery", frontendToken),
		// testing/shop's React storefront, when it is pointed at this instance (see README).
		tracewaybackend.WithDefaultProject("Shoply Storefront", "react", shopToken),
		tracewaybackend.WithDefaultProject("Traceway Monitoring", "opentelemetry", monitoringToken),
		tracewaybackend.WithDefaultProject("Flutter App", "flutter", flutterToken),
		tracewaybackend.WithDefaultProjectSourceMapToken("Flutter App", flutterUploadToken),
		tracewaybackend.WithDefaultProject("iOS App", "ios", iosToken),
		tracewaybackend.WithDefaultProjectSourceMapToken("iOS App", iosUploadToken),
		tracewaybackend.WithDefaultProject("Android App", "android", androidToken),
		tracewaybackend.WithDefaultProjectSourceMapToken("Android App", androidUploadToken),
		tracewaybackend.WithMonitoringURL(monitoringToken+"@http://"+tracewayHost+"/api/report"),
	)

	time.Sleep(2 * time.Second)

	ctx := context.Background()

	backendSvc, err := initOtelService(ctx, backendServiceName, backendToken)
	if err != nil {
		panic(err)
	}
	defer backendSvc.shutdown(ctx)

	workerSvc, err := initOtelService(ctx, workerServiceName, backendToken)
	if err != nil {
		panic(err)
	}
	defer workerSvc.shutdown(ctx)

	attrTestSvc, err := initOtelService(ctx, "attr-test-service", backendToken,
		attribute.String("os.description", "7.0.11-orbstack-00360-gc9bc4d96ac70 #1 SMP PREEMPT_DYNAMIC Thu Jun 4 16:40:25 UTC 2026 aarch64 GNU/Linux"),
		attribute.String("os.version", "#1 SMP PREEMPT_DYNAMIC Thu Jun 4 16:40:25 UTC 2026"),
		attribute.String("host.id", strings.Repeat("f3b47b65006f", 6)),
		attribute.String("process.command_line", "/usr/local/sbin/php-fpm --nodaemonize --fpm-config /usr/local/etc/php-fpm.d/www.conf --force-stderr"),
	)
	if err != nil {
		panic(err)
	}
	defer attrTestSvc.shutdown(ctx)

	router := gin.Default()

	router.Use(func(c *gin.Context) {
		origin := c.GetHeader("Origin")
		if origin != "" {
			c.Header("Access-Control-Allow-Origin", origin)
		}
		c.Header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
		c.Header("Access-Control-Allow-Headers", "Content-Type, Authorization, traceway-trace-id")
		c.Header("Access-Control-Expose-Headers", "traceway-trace-id")
		if c.Request.Method == "OPTIONS" {
			c.AbortWithStatus(http.StatusNoContent)
			return
		}
		c.Next()
	})

	router.Use(otelgin.Middleware(backendServiceName, otelgin.WithTracerProvider(backendSvc.tp), otelgin.WithPropagators(propagation.TraceContext{})))

	index, cdn, chat := withTracewayHost(indexHTML), withTracewayHost(cdnHTML), withTracewayHost(chatHTML)
	router.GET("/", func(c *gin.Context) {
		c.Data(http.StatusOK, "text/html; charset=utf-8", index)
	})

	router.GET("/cdn", func(c *gin.Context) {
		c.Data(http.StatusOK, "text/html; charset=utf-8", cdn)
	})

	router.GET("/chat", func(c *gin.Context) {
		c.Data(http.StatusOK, "text/html; charset=utf-8", chat)
	})

	registerAIChatRoutes(router, backendSvc)

	staticSub, _ := fs.Sub(staticFS, "static")
	router.GET("/static/*file", func(c *gin.Context) {
		name := strings.TrimPrefix(c.Param("file"), "/")
		content, err := fs.ReadFile(staticSub, name)
		if err != nil {
			c.Status(http.StatusNotFound)
			return
		}
		c.Data(http.StatusOK, mime.TypeByExtension(path.Ext(name)), withTracewayHost(content))
	})

	router.GET("/api/test-error", func(c *gin.Context) {
		ctx := c.Request.Context()
		backendSvc.log(ctx, otellog.SeverityInfo, "INFO", "received test-error request")
		time.Sleep(time.Duration(20+rand.IntN(80)) * time.Millisecond)
		err := errors.New("simulated backend error for distributed trace testing")
		backendSvc.log(ctx, otellog.SeverityError, "ERROR", "handler failed: "+err.Error())
		span := trace.SpanFromContext(ctx)
		span.RecordError(err, trace.WithStackTrace(true))
		span.SetStatus(codes.Error, err.Error())
		c.JSON(http.StatusInternalServerError, gin.H{"error": err.Error()})
	})

	router.GET("/api/test-success", func(c *gin.Context) {
		ctx := c.Request.Context()
		backendSvc.log(ctx, otellog.SeverityDebug, "DEBUG", "test-success entered")
		time.Sleep(time.Duration(20+rand.IntN(80)) * time.Millisecond)
		backendSvc.log(ctx, otellog.SeverityInfo, "INFO", "test-success completed")
		c.JSON(http.StatusOK, gin.H{"message": "success"})
	})

	router.GET("/api/test-log-levels", func(c *gin.Context) {
		ctx := c.Request.Context()
		backendSvc.log(ctx, otellog.SeverityTrace1, "TRACE", "trace-level log for visual testing")
		backendSvc.log(ctx, otellog.SeverityDebug, "DEBUG", "debug: cache miss, falling back to db")
		backendSvc.log(ctx, otellog.SeverityInfo, "INFO", "info: request accepted")
		backendSvc.log(ctx, otellog.SeverityWarn, "WARN", "warn: connection pool at 80% capacity")
		backendSvc.log(ctx, otellog.SeverityError, "ERROR", "error: downstream returned non-2xx")
		backendSvc.log(ctx, otellog.SeverityFatal, "FATAL", "fatal: synthetic fatal for UI testing, nothing is actually broken")
		c.JSON(http.StatusOK, gin.H{"emitted": 6})
	})

	router.GET("/api/test-spans-with-logs", func(c *gin.Context) {
		ctx := c.Request.Context()
		backendSvc.log(ctx, otellog.SeverityInfo, "INFO", "handler: entering /test-spans-with-logs")

		authCtx, authSpan := backendSvc.tr.Start(ctx, "auth.verify", trace.WithAttributes(
			attribute.String("auth.method", "bearer"),
			attribute.Int("user.id", 42),
		))
		backendSvc.log(authCtx, otellog.SeverityInfo, "INFO", "auth: token verified")
		time.Sleep(5 * time.Millisecond)
		authSpan.End()

		dbCtx, dbSpan := backendSvc.tr.Start(ctx, "db.query", trace.WithAttributes(
			attribute.String("db.system", "sqlite"),
			attribute.String("db.operation", "SELECT"),
			attribute.String("db.collection.name", "users"),
		))
		backendSvc.log(dbCtx, otellog.SeverityDebug, "DEBUG", "db: executing SELECT * FROM users WHERE id = ?")
		time.Sleep(20 * time.Millisecond)

		cacheCtx, cacheSpan := backendSvc.tr.Start(dbCtx, "cache.lookup", trace.WithAttributes(
			attribute.String("cache.key", "user:42"),
			attribute.Bool("cache.hit", true),
		))
		backendSvc.log(cacheCtx, otellog.SeverityInfo, "INFO", "cache: key user:42 -> hit")
		time.Sleep(2 * time.Millisecond)
		cacheSpan.End()

		backendSvc.log(dbCtx, otellog.SeverityWarn, "WARN", "db: query took longer than expected",
			attribute.String("threshold_ms", "20"))
		dbSpan.End()

		backendSvc.log(ctx, otellog.SeverityInfo, "INFO", "handler: returning 200")
		c.JSON(http.StatusOK, gin.H{"status": "ok"})
	})

	router.GET("/api/test-distributed-logs", func(c *gin.Context) {
		ctx := c.Request.Context()
		traceId := trace.SpanContextFromContext(ctx).TraceID().String()

		backendSvc.log(ctx, otellog.SeverityInfo, "INFO", "backend: received request, about to call worker",
			attribute.String("trace_id", traceId))

		workerCtx, workerSpan := workerSvc.tr.Start(ctx, "worker.process-job",
			trace.WithSpanKind(trace.SpanKindConsumer))

		workerSvc.log(workerCtx, otellog.SeverityInfo, "INFO", "worker: starting job",
			attribute.String("trace_id", traceId))
		time.Sleep(15 * time.Millisecond)
		workerSvc.log(workerCtx, otellog.SeverityDebug, "DEBUG", "worker: step 1 complete")
		time.Sleep(15 * time.Millisecond)
		workerSvc.log(workerCtx, otellog.SeverityWarn, "WARN", "worker: retryable downstream error, will retry once")
		time.Sleep(10 * time.Millisecond)
		workerSvc.log(workerCtx, otellog.SeverityInfo, "INFO", "worker: job complete")
		workerSpan.End()

		backendSvc.log(ctx, otellog.SeverityInfo, "INFO", "backend: worker reported success, returning 200")
		c.JSON(http.StatusOK, gin.H{
			"status":  "ok",
			"traceId": traceId,
		})
	})

	router.GET("/api/test-long-attributes", func(c *gin.Context) {
		ctx := c.Request.Context()
		longToken := strings.Repeat("0646a849a52752904984ab92b2a39f1c", 12)
		span := trace.SpanFromContext(ctx)
		span.SetAttributes(
			attribute.String("request.signature", longToken),
			attribute.String("http.user_agent", "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"),
		)
		c.JSON(http.StatusOK, gin.H{"status": "ok"})
	})

	router.GET("/api/test-long-log-attributes", func(c *gin.Context) {
		ctx := c.Request.Context()
		longToken := strings.Repeat("0646a849a52752904984ab92b2a39f1c", 12)
		attrTestSvc.log(ctx, otellog.SeverityDebug, "DEBUG",
			"log line with long attributes; unbroken debug context: "+longToken,
			attribute.String("auth.token", longToken),
			attribute.String("stack.preview", "goroutine 1 [running]:\nmain.handler(0x14000123456)\n\t/app/main.go:42 +0x1f4\nmain.process(0x14000123456)\n\t/app/worker.go:88 +0x2bc"),
			attribute.String("payload.json", `{"user":{"id":"0646a849a52752904984ab92b2a39f1c","token":"`+longToken+`"}}`),
		)
		c.JSON(http.StatusOK, gin.H{"status": "ok"})
	})

	router.GET("/api/test-template-logs", func(c *gin.Context) {
		ctx := c.Request.Context()
		for i := 0; i < 3; i++ {
			requestId := uuid.NewString()
			backendSvc.log(ctx, otellog.SeverityDebug, "DEBUG",
				"Incoming call received.ProviderClientId: {ProviderClientId}, CallerId: {CallerId}, Method: {Method}, RequestId: {RequestId}",
				attribute.String("ProviderClientId", "[Devices, dusan-macbook, 1, rpc]"),
				attribute.String("CallerId", "[Portal, web-6f2c, 0, rpc]"),
				attribute.String("Method", "EnterManualMode"),
				attribute.String("RequestId", requestId),
			)
			backendSvc.log(ctx, otellog.SeverityDebug, "DEBUG",
				"Call handled successfully.ProviderClientId: {ProviderClientId},RequestId: {RequestId},Method: {MethodIdentity}",
				attribute.String("ProviderClientId", "[Devices, dusan-macbook, 1, rpc]"),
				attribute.String("RequestId", requestId),
				attribute.String("MethodIdentity", "MethodIdentity { Namespace = MqttComm.Devices, Name = EnterManualMode }"),
			)
		}
		// Format spec after the name + a non-string attribute value.
		backendSvc.log(ctx, otellog.SeverityWarn, "WARN",
			"Slow provider response.Provider: {Provider}, Elapsed: {ElapsedMs:N0}ms",
			attribute.String("Provider", "Devices"),
			attribute.Int("ElapsedMs", 1874),
		)
		// {MaxAttempts} has no matching attribute and must render literally.
		backendSvc.log(ctx, otellog.SeverityInfo, "INFO",
			"Retrying delivery.Attempt: {Attempt} of {MaxAttempts}",
			attribute.String("Attempt", "2"),
		)
		c.JSON(http.StatusOK, gin.H{"status": "ok"})
	})

	router.GET("/api/test-sse", func(c *gin.Context) {
		span := trace.SpanFromContext(c.Request.Context())
		span.SetAttributes(attribute.Bool("traceway.is_stream", true))
		writeSSEStream(c, 30*time.Second, time.Second)
	})

	router.GET("/api/test-sse-short", func(c *gin.Context) {
		span := trace.SpanFromContext(c.Request.Context())
		span.SetAttributes(attribute.Bool("traceway.is_stream", true))
		writeSSEStream(c, 5*time.Second, 500*time.Millisecond)
	})

	router.GET("/api/test-long-poll", func(c *gin.Context) {
		span := trace.SpanFromContext(c.Request.Context())
		span.SetAttributes(attribute.Bool("traceway.is_stream", true))
		time.Sleep(10 * time.Second)
		c.JSON(http.StatusOK, gin.H{"status": "ok", "via": "long-poll"})
	})

	fmt.Println()
	fmt.Println("=================================================")
	fmt.Printf("  Node build:       http://localhost:%d\n", appPort)
	fmt.Printf("  CDN (no build):   http://localhost:%d/cdn\n", appPort)
	fmt.Printf("  AI chat:          http://localhost:%d/chat\n", appPort)
	fmt.Printf("  Dashboard:        http://%s\n", tracewayHost)
	fmt.Println("  Login:            admin@localhost.com / admin")
	if os.Getenv("ORCAROUTER_API_KEY") == "" && os.Getenv("CHEAPER_INFERENCE_API_KEY") == "" && os.Getenv("UBERLLM_API_KEY") == "" && os.Getenv("WORLDROUTER_API_KEY") == "" && os.Getenv("NODECODE_API_KEY") == "" && os.Getenv("ATLARA_API_KEY") == "" && os.Getenv("ATLASCLOUD_API_KEY") == "" && os.Getenv("HOPSCOTCH_API_KEY") == "" && os.Getenv("OPENROUTER_API_KEY") == "" {
		fmt.Println()
		fmt.Println("  WARNING: ORCAROUTER_API_KEY / CHEAPER_INFERENCE_API_KEY / UBERLLM_API_KEY / WORLDROUTER_API_KEY / NODECODE_API_KEY / ATLARA_API_KEY / ATLASCLOUD_API_KEY / HOPSCOTCH_API_KEY / OPENROUTER_API_KEY is not set (.env) - /chat will not work")
	}
	fmt.Println()
	fmt.Println("  OTel logs test endpoints (hit with curl or browser):")
	fmt.Printf("    curl http://localhost:%d/api/test-error\n", appPort)
	fmt.Printf("    curl http://localhost:%d/api/test-success\n", appPort)
	fmt.Printf("    curl http://localhost:%d/api/test-log-levels\n", appPort)
	fmt.Printf("    curl http://localhost:%d/api/test-spans-with-logs\n", appPort)
	fmt.Printf("    curl http://localhost:%d/api/test-distributed-logs\n", appPort)
	fmt.Printf("    curl http://localhost:%d/api/test-long-attributes\n", appPort)
	fmt.Printf("    curl http://localhost:%d/api/test-long-log-attributes\n", appPort)
	fmt.Printf("    curl http://localhost:%d/api/test-template-logs\n", appPort)
	fmt.Println()
	fmt.Println("  Streaming endpoints (is_stream — expect a 'Stream' badge):")
	fmt.Printf("    curl -N http://localhost:%d/api/test-sse\n", appPort)
	fmt.Printf("    curl -N http://localhost:%d/api/test-sse-short\n", appPort)
	fmt.Printf("    curl http://localhost:%d/api/test-long-poll\n", appPort)
	fmt.Println("=================================================")
	fmt.Println()

	router.Run(fmt.Sprintf(":%d", appPort))
}
func writeSSEStream(c *gin.Context, duration, interval time.Duration) {
	c.Writer.Header().Set("Content-Type", "text/event-stream")
	c.Writer.Header().Set("Cache-Control", "no-cache")
	c.Writer.Header().Set("Connection", "keep-alive")
	c.Writer.Header().Set("X-Accel-Buffering", "no")
	c.Writer.WriteHeader(http.StatusOK)
	c.Writer.Flush()

	ticker := time.NewTicker(interval)
	defer ticker.Stop()
	timeout := time.After(duration)

	clientGone := c.Request.Context().Done()
	tick := 0
	for {
		select {
		case <-clientGone:
			return
		case <-timeout:
			return
		case t := <-ticker.C:
			tick++
			fmt.Fprintf(c.Writer, "event: tick\ndata: {\"n\":%d,\"time\":\"%s\"}\n\n", tick, t.Format(time.RFC3339Nano))
			c.Writer.Flush()
		}
	}
}
