package controllers

import (
	"context"
	"errors"
	"net/http"
	"strings"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
)

func getVisitorPaths(c *gin.Context) {
	projectId, err := middleware.GetProjectId(c)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("RequireProjectAccess middleware must be applied: %w", err))
		return
	}
	from, fromErr := time.Parse(time.RFC3339Nano, c.Query("from"))
	to, toErr := time.Parse(time.RFC3339Nano, c.Query("to"))
	if fromErr != nil || toErr != nil || !from.Before(to) {
		c.JSON(http.StatusBadRequest, gin.H{"error": "from and to must be RFC 3339 times, from before to"})
		return
	}
	if to.Sub(from) > 90*24*time.Hour {
		c.JSON(http.StatusUnprocessableEntity, gin.H{"error": "Choose a period of 90 days or less."})
		return
	}
	ctx, cancel := context.WithTimeout(c.Request.Context(), 15*time.Second)
	defer cancel()
	paths, err := telemetry.LogRecordRepository.VisitorPaths(ctx, shared.VisitorPathQuery{
		ProjectId: projectId, From: from, To: to, EventName: strings.TrimSpace(c.Query("event")),
	})
	if errors.Is(ctx.Err(), context.Canceled) {
		return
	}
	if errors.Is(err, shared.ErrVisitorPathReadLimit) || errors.Is(ctx.Err(), context.DeadlineExceeded) {
		c.JSON(http.StatusUnprocessableEntity, gin.H{"error": "The selected period has too much data to load. Choose a shorter period."})
		return
	}
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("loading visitor paths: %w", err))
		return
	}
	c.JSON(http.StatusOK, paths)
}
