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

// List backs the dashboard's Coding Agents popup, which polls it while it is open and shows a new
// connection as soon as its family appears.
func (c *agentConnectionController) List(ctx *gin.Context) {
	userId := middleware.GetUserId(ctx)

	connections, err := transactional.RefreshTokenRepository.ListActiveByUser(db.BindContext(ctx, db.DB), userId, time.Now())
	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("list agent connections: %w", err))
		return
	}
	ctx.JSON(http.StatusOK, connections)
}

// Delete signs one agent out: its refresh tokens are revoked, and with them the access tokens
// issued with them (see JWTClaims.FamilyId).
func (c *agentConnectionController) Delete(ctx *gin.Context) {
	removed, err := transactional.RefreshTokenRepository.RevokeFamilyOfUser(db.GetTx(ctx), ctx.Param("id"), middleware.GetUserId(ctx))
	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("remove agent connection: %w", err))
		return
	}
	if !removed {
		ctx.JSON(http.StatusNotFound, gin.H{"error": "Connection not found"})
		return
	}
	ctx.JSON(http.StatusOK, gin.H{"success": true})
}

var AgentConnectionController = agentConnectionController{}
