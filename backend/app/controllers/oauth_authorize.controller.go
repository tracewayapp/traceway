package controllers

import (
	"database/sql"
	"errors"
	"fmt"
	"net/http"
	"strings"

	"github.com/gin-gonic/gin"

	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
	"github.com/tracewayapp/traceway/backend/v2/app/services/authserver"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
)

type oauthAuthorizeController struct{}

func (c *oauthAuthorizeController) Register(ctx *gin.Context) {
	setTokenResponseHeaders(ctx)

	var req models.RegisterClientRequest
	if err := ctx.ShouldBindJSON(&req); err != nil {
		ctx.JSON(http.StatusBadRequest, gin.H{"error": "invalid_client_metadata", "error_description": "body must be a JSON object with client_name and redirect_uris"})
		return
	}

	client, err := authserver.RegisterClient(db.GetTx(ctx), req.ClientName, req.RedirectUris)
	if err != nil {
		if errors.Is(err, authserver.ErrInvalidClientMetadata) {
			ctx.JSON(http.StatusBadRequest, gin.H{
				"error":             "invalid_client_metadata",
				"error_description": strings.TrimPrefix(err.Error(), "invalid_client_metadata: "),
			})
			return
		}
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("oauth register: %w", err))
		return
	}

	ctx.JSON(http.StatusCreated, models.RegisterClientResponse{
		ClientId:                client.Id,
		ClientName:              client.Name,
		RedirectUris:            client.RedirectUris,
		GrantTypes:              []string{"authorization_code", "refresh_token"},
		ResponseTypes:           []string{"code"},
		TokenEndpointAuthMethod: "none",
		ClientIdIssuedAt:        client.CreatedAt.Unix(),
	})
}

func (c *oauthAuthorizeController) Lookup(ctx *gin.Context) {
	clientId := ctx.Query("client_id")
	if clientId == "" {
		ctx.JSON(http.StatusBadRequest, gin.H{"error": "client_id is required"})
		return
	}

	client, err := transactional.OauthClientRepository.FindById(db.BindContext(ctx, db.DB), clientId)
	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("oauth client lookup: %w", err))
		return
	}
	if client == nil {
		ctx.JSON(http.StatusNotFound, gin.H{"error": "not_found"})
		return
	}
	grantee, err := findAgentGrantee(ctx, middleware.GetUserId(ctx))
	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("oauth client lookup: %w", err))
		return
	}
	ctx.JSON(http.StatusOK, models.OauthClientLookupResponse{ClientName: client.Name, Grantee: grantee})
}

// findAgentGrantee reads the approving user and every organization of theirs,
// since an agent login is not limited to one organization: it reaches every
// project the user can read.
func findAgentGrantee(ctx *gin.Context, userId int) (*models.AgentGrantee, error) {
	return db.ExecuteTransactionContext(ctx, func(tx *sql.Tx) (*models.AgentGrantee, error) {
		user, err := transactional.UserRepository.FindById(tx, userId)
		if err != nil {
			return nil, err
		}
		if user == nil {
			return nil, fmt.Errorf("user %d not found", userId)
		}
		organizations, err := transactional.OrganizationRepository.FindAgentGrantOrganizations(tx, userId)
		if err != nil {
			return nil, err
		}
		if organizations == nil {
			organizations = []*models.AgentGrantOrganization{}
		}
		return &models.AgentGrantee{Name: user.Name, Email: user.Email, Organizations: organizations}, nil
	})
}

func (c *oauthAuthorizeController) Approve(ctx *gin.Context) {
	var req models.AuthorizeApproveRequest
	if err := ctx.ShouldBindJSON(&req); err != nil {
		ctx.JSON(http.StatusBadRequest, gin.H{"error": "invalid_request"})
		return
	}

	redirectTo, err := authserver.ApproveAuthorization(db.GetTx(ctx), middleware.GetUserId(ctx), req, authserver.IssuerBaseURLFromRequest(ctx))
	if err != nil {
		writeAuthorizeError(ctx, err)
		return
	}
	ctx.JSON(http.StatusOK, models.AuthorizeRedirectResponse{RedirectTo: redirectTo})
}

func (c *oauthAuthorizeController) Deny(ctx *gin.Context) {
	var req models.AuthorizeDenyRequest
	if err := ctx.ShouldBindJSON(&req); err != nil {
		ctx.JSON(http.StatusBadRequest, gin.H{"error": "invalid_request"})
		return
	}

	redirectTo, err := authserver.DenyAuthorization(db.BindContext(ctx, db.DB), req.ClientId, req.RedirectUri, req.State)
	if err != nil {
		writeAuthorizeError(ctx, err)
		return
	}
	ctx.JSON(http.StatusOK, models.AuthorizeRedirectResponse{RedirectTo: redirectTo})
}

func writeAuthorizeError(ctx *gin.Context, err error) {
	switch {
	case errors.Is(err, authserver.ErrUnknownClient):
		ctx.JSON(http.StatusBadRequest, gin.H{"error": "invalid_client"})
	case errors.Is(err, authserver.ErrInvalidRedirect):
		ctx.JSON(http.StatusBadRequest, gin.H{"error": "invalid_redirect_uri"})
	case errors.Is(err, authserver.ErrInvalidChallenge), errors.Is(err, authserver.ErrInvalidGrantRequest):
		ctx.JSON(http.StatusBadRequest, gin.H{"error": "invalid_request"})
	case errors.Is(err, authserver.ErrInvalidTarget):
		ctx.JSON(http.StatusBadRequest, gin.H{"error": "invalid_target"})
	default:
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("oauth authorize: %w", err))
	}
}

var OauthAuthorizeController = oauthAuthorizeController{}
