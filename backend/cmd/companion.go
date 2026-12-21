package cmd

import (
	"context"
	"fmt"
	"net"
	"net/http"
	"net/netip"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/cache"
	"github.com/tracewayapp/traceway/backend/v2/app/companion"
	"github.com/tracewayapp/traceway/backend/v2/app/config"
	"github.com/tracewayapp/traceway/backend/v2/app/controllers"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"

	"github.com/gin-gonic/gin"
	"github.com/joho/godotenv"
)

const companionEventPoll = time.Second

// RunCompanion serves only what the embedding application added to this backend: its
// ExtensionRoutes, hooks and PostStartupHooks. The dashboard, the API, ingest and every background
// worker of the core belong to the server in front of it (the Rust backend with
// TRACEWAY_COMPANION_URL set to this address), which uses the same databases and environment.
//
// addr must be a loopback address: the server vouches for the client's IP in X-Forwarded-For. The
// migrations of both run here, so start it first.
func RunCompanion(addr string) {
	godotenv.Load()
	cfg := config.LoadFromEnv()
	config.Init(cfg)

	selfMonitoringToken := startSelfMonitoring(cfg.MonitoringTracewayURL)

	if host, _, err := net.SplitHostPort(addr); err != nil || !net.ParseIP(host).IsLoopback() {
		exitOnMisconfiguration(fmt.Sprintf("FATAL: the companion cannot listen on %q", addr), "Use a loopback address and a port, for example 127.0.0.1:8090")
	}
	if cfg.DBType != "postgres" {
		exitOnMisconfiguration("FATAL: the companion needs PostgreSQL, which it shares with the server", "Set DB_TYPE=postgres and build with -tags 'transactional_pg telemetry_ch'")
	}

	openStores(cfg, true)

	ctx := context.Background()
	if err := cache.ProjectCache.Init(ctx); err != nil {
		panic(fmt.Errorf("projects cache could not be initialized: %w", err))
	}
	if err := cache.SdkConfigCache.Init(ctx); err != nil {
		panic(fmt.Errorf("SDK config cache could not be initialized: %w", err))
	}

	startExtensions(ctx)
	companion.StartEvents(ctx, companionEventPoll)

	router, err := companionRouter(selfMonitoringToken)
	if err != nil {
		panic(err)
	}
	listener, err := net.Listen("tcp", addr)
	if err != nil {
		panic(fmt.Errorf("companion could not listen on %s: %w", addr, err))
	}
	notifySystemd(ctx)
	config.Logln("Starting the companion on " + listener.Addr().String())
	serveHTTP(router, listener)
}

func companionRouter(selfMonitoringToken string) (*gin.Engine, error) {
	router := gin.New()
	router.Use(gin.Recovery(), middleware.GuardBodyReads(middleware.DefaultBodyIdle, middleware.DefaultBodyTotal))
	if err := router.SetTrustedProxies([]string{"127.0.0.0/8", "::1"}); err != nil {
		return nil, err
	}

	// Ahead of the logger and self-monitoring: the server calls these all the time.
	router.GET("/health", func(c *gin.Context) {
		c.String(http.StatusOK, "OK")
	})
	companion.Register(router)

	router.Use(gin.Logger(), middleware.SecurityHeaders, serverAddress)
	if selfMonitoringToken != "" {
		router.Use(middleware.SelfMonitoring(selfMonitoringToken)...)
	}
	api := router.Group("/api")
	for _, register := range controllers.ExtensionRoutes {
		register(api)
	}
	router.NoRoute(func(c *gin.Context) {
		c.JSON(http.StatusNotFound, gin.H{"error": "Not found"})
	})
	return router, nil
}

// serverAddress makes http.LocalAddrContextKey name the listener of the server in front, as it does
// inside Run: extensions call the core's own API and MCP mount there. The server sets the header on
// every request it forwards.
func serverAddress(c *gin.Context) {
	if addr, err := netip.ParseAddrPort(c.GetHeader("X-Traceway-Server")); err == nil {
		ctx := context.WithValue(c.Request.Context(), http.LocalAddrContextKey, net.TCPAddrFromAddrPort(addr))
		c.Request = c.Request.WithContext(ctx)
	}
	c.Request.Header.Del("X-Traceway-Server")
	c.Next()
}
