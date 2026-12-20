// Подсказки доступны через те же авторизованные запросы, что и выборки таблиц.
package controllers

import (
	"context"
	"errors"
	"net/http"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
)

func filterSuggestions(c *gin.Context, s *shared.FilterSuggestion, from, to time.Time, load func(context.Context) ([]string, error)) {
	if !from.Before(to) || to.Sub(from) > 90*24*time.Hour || len(s.Key) > 512 || len(s.Field) > 64 || len(s.Search) > 1024 {
		c.JSON(422, gin.H{"error": "Invalid suggestion request or time range (maximum 90 days)."})
		return
	}
	ctx, cancel := context.WithTimeout(c.Request.Context(), 4*time.Second)
	defer cancel()
	values, err := load(ctx)
	switch {
	case errors.Is(ctx.Err(), context.Canceled):
		return
	case errors.Is(err, shared.ErrSuggestion), errors.Is(ctx.Err(), context.DeadlineExceeded):
		c.JSON(422, gin.H{"error": "Suggestions unavailable for this selection."})
	case err != nil:
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("loading filter suggestions: %w", err))
	default:
		c.JSON(http.StatusOK, gin.H{"suggestions": values})
	}
}
