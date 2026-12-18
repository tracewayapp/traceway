package controllers

import (
	"net/http"
	"time"

	"github.com/gin-gonic/gin"

	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
)

type agentConnectionController struct{}

// List backs the "See it connect" step of the dashboard's agent setup card, which polls it while
// the card is open and turns green when a family that was not there before appears.
func (c *agentConnectionController) List(ctx *gin.Context) {
	userId := middleware.GetUserId(ctx)

	connections, err := transactional.RefreshTokenRepository.ListActiveByUser(db.BindContext(ctx, db.DB), userId, time.Now())
	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("list agent connections: %w", err))
		return
	}
	ctx.JSON(http.StatusOK, connections)
}

var AgentConnectionController = agentConnectionController{}
