package controllers

import (
	"context"
	"encoding/json"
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
	query := shared.VisitorPathQuery{ProjectId: projectId, From: from, To: to}
	switch c.Query("depth") {
	case "", "5":
		query.MaxSteps = 5
	case "10":
		query.MaxSteps = 10
	case "20":
		query.MaxSteps = 20
	case "all":
		query.MaxSteps = -1
	default:
		c.JSON(http.StatusBadRequest, gin.H{"error": "Choose a depth of 5, 10, 20, or all."})
		return
	}
	if name := strings.TrimSpace(c.Query("event")); name != "" {
		query.Filters = append(query.Filters, shared.VisitorPathFilter{Key: "event.name", Value: name})
	}
	rawFilters := c.QueryArray("filter")
	if len(rawFilters)+len(query.Filters) > shared.VisitorPathMaxFilters {
		c.JSON(http.StatusBadRequest, gin.H{"error": "Choose at most 16 session filters."})
		return
	}
	for _, raw := range rawFilters {
		var filter shared.VisitorPathFilter
		if err := json.Unmarshal([]byte(raw), &filter); err != nil || strings.TrimSpace(filter.Key) == "" || filter.Value == "" {
			c.JSON(http.StatusBadRequest, gin.H{"error": "Each filter needs an attribute key and value."})
			return
		}
		query.Filters = append(query.Filters, filter)
	}
	switch c.Query("suggest") {
	case "":
	case "keys":
		query.Suggestions = &shared.VisitorPathSuggestions{}
	case "values":
		key := strings.TrimSpace(c.Query("key"))
		if key == "" {
			c.JSON(http.StatusBadRequest, gin.H{"error": "Choose an attribute key."})
			return
		}
		query.Suggestions = &shared.VisitorPathSuggestions{Key: key, Search: strings.ToLower(c.Query("search"))}
	default:
		c.JSON(http.StatusBadRequest, gin.H{"error": "Choose key or value suggestions."})
		return
	}
	ctx, cancel := context.WithTimeout(c.Request.Context(), 15*time.Second)
	defer cancel()
	paths, err := telemetry.LogRecordRepository.VisitorPaths(ctx, query)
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
