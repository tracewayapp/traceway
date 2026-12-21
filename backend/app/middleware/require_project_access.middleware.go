package middleware

import (
	"database/sql"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
	"net/http"

	"github.com/gin-gonic/gin"
	"github.com/google/uuid"
)

// RequireProjectAccess middleware validates that the authenticated user has access to the requested project.
// A user can access a project if they are a member of the project's organization.
// This middleware should be applied AFTER UseAppAuth.
var RequireProjectAccess gin.HandlerFunc

func InitRequireProjectAccess() {
	RequireProjectAccess = func(c *gin.Context) {
		userId := GetUserId(c)
		if userId == 0 {
			c.AbortWithStatus(http.StatusUnauthorized)
			return
		}

		projectId := extractProjectId(c)
		if projectId == uuid.Nil {
			// you are not authorized to access a no project id, this is just a bad request
			c.AbortWithStatus(http.StatusBadRequest)
			return
		}

		hasAccess, err := db.ExecuteTransactionContext(c, func(tx *sql.Tx) (bool, error) {
			return transactional.ProjectRepository.UserHasAccess(tx, projectId, userId)
		})

		if err != nil {
			c.AbortWithError(http.StatusInternalServerError, err)
			return
		}

		if !hasAccess {
			c.AbortWithStatusJSON(http.StatusForbidden, gin.H{"error": "Access denied"})
			return
		}

		c.Set(ProjectIdContextKey, projectId)
		c.Next()
	}
}

// extractProjectId reads a :projectId path parameter, else ?projectId=. A
// Prometheus or Loki client appends its API paths to a base URL and cannot add a query,
// and a path that names a project must not serve another one.
func extractProjectId(c *gin.Context) uuid.UUID {
	projectIdStr := c.Param("projectId")
	if projectIdStr == "" {
		projectIdStr = c.Query("projectId")
	}
	if projectIdStr != "" {
		if id, err := uuid.Parse(projectIdStr); err == nil {
			return id
		}
	}

	return uuid.Nil
}
