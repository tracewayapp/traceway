package controllers

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"net/http"
	"net/url"
	"strings"

	"github.com/tracewayapp/traceway/backend/v2/app/cache"
	"github.com/tracewayapp/traceway/backend/v2/app/config"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
	"github.com/tracewayapp/traceway/backend/v2/app/services"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"

	"github.com/gin-gonic/gin"
	"github.com/markbates/goth"
	"github.com/markbates/goth/gothic"
)

type oauthController struct{}

type oauthProvidersResponse struct {
	Providers            []string          `json:"providers"`
	ProviderLabels       map[string]string `json:"providerLabels"`
	PasswordLoginEnabled bool              `json:"passwordLoginEnabled"`
}

type finishOAuthSetupRequest struct {
	OrganizationName string `json:"organizationName" binding:"required"`
	Timezone         string `json:"timezone" binding:"required"`
	ProjectName      string `json:"projectName"`
	Framework        string `json:"framework"`
}

func (a oauthController) ListProviders(c *gin.Context) {
	passwordEnabled := !config.Config.PasswordLoginDisabled()
	if services.OAuthService == nil {
		c.JSON(http.StatusOK, oauthProvidersResponse{Providers: []string{}, ProviderLabels: map[string]string{}, PasswordLoginEnabled: passwordEnabled})
		return
	}
	labels := map[string]string{}
	if name := services.OAuthService.OIDCDisplayName(); name != "" {
		labels["oidc"] = name
	}
	c.JSON(http.StatusOK, oauthProvidersResponse{
		Providers:            services.OAuthService.EnabledProviders(),
		ProviderLabels:       labels,
		PasswordLoginEnabled: passwordEnabled,
	})
}

func (a oauthController) Begin(c *gin.Context) {
	provider := c.Param("provider")
	if services.OAuthService == nil || !services.OAuthService.IsProviderEnabled(provider) {
		c.JSON(http.StatusBadRequest, gin.H{"error": "Unknown OAuth provider"})
		return
	}

	req := c.Request.WithContext(context.WithValue(c.Request.Context(), gothic.ProviderParamKey, externalToGothProvider(provider)))
	gothic.BeginAuthHandler(c.Writer, req)
}

func (a oauthController) Callback(c *gin.Context) {
	provider := c.Param("provider")
	if services.OAuthService == nil || !services.OAuthService.IsProviderEnabled(provider) {
		a.redirectError(c, "oauth_failed")
		return
	}

	// A callback without a code is the provider reporting a refusal (the user
	// cancelled consent: ?error=access_denied) or someone opening the URL
	// directly. Exchanging the empty code would only produce a provider error.
	if c.Query("code") == "" {
		a.redirectError(c, "oauth_failed")
		return
	}

	req := c.Request.WithContext(context.WithValue(c.Request.Context(), gothic.ProviderParamKey, externalToGothProvider(provider)))
	gothUser, err := gothic.CompleteUserAuth(c.Writer, req)
	if err != nil {
		// A callback without a matching session is a client-side condition
		// (bots probing the URL, replayed or stale callbacks, sessions expiring
		// past their TTL), not an application failure, so it is deliberately
		// not captured. gothic exposes no sentinel for it, hence the message match.
		if !strings.Contains(err.Error(), "could not find a matching session") {
			traceway.CaptureException(fmt.Errorf("OAuth complete failed (provider=%s): %w", provider, err))
		}
		a.redirectError(c, "oauth_failed")
		return
	}

	if gothUser.Email == "" {
		a.redirectError(c, "oauth_no_email")
		return
	}

	user, err := a.findOrCreateUser(c, provider, gothUser)
	if err != nil {
		return
	}

	tx := db.GetTx(c)

	if oauthLoginProvesEmail(provider, gothUser.RawData, user) {
		if err := transactional.UserRepository.MarkEmailVerified(tx, user.Id, gothUser.Email); err != nil {
			c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("OAuth callback: record verified email: %w", err))
			return
		}
	}

	var mappedRole string
	if provider == "oidc" && services.OAuthService.OIDCRoleClaimEnabled() {
		mappedRole = services.OAuthService.ResolveRole(gothUser.RawData)
	}

	memberships, err := transactional.OrganizationRepository.FindByUserIdWithRoles(tx, user.Id)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("OAuth callback: load memberships: %w", err))
		return
	}
	needsSetup := len(memberships) == 0

	if needsSetup && config.Config.CloudMode != "true" && provider == "oidc" && services.OAuthService.OIDCAutoCreateEnabled() {
		org, err := a.resolveOIDCOrg(tx, gothUser.RawData)
		if err != nil {
			c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("OAuth callback: resolve org for auto-join: %w", err))
			return
		}
		if org != nil {
			role := "user"
			if mappedRole != "" {
				role = mappedRole
			}
			if _, err := transactional.OrganizationRepository.AddUser(tx, org.Id, user.Id, role); err != nil {
				c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("OAuth callback: auto-join org: %w", err))
				return
			}
			needsSetup = false
		}
	} else if mappedRole != "" && !needsSetup {
		for _, m := range memberships {
			if m.Role == "owner" {
				continue
			}
			if err := transactional.OrganizationRepository.UpdateUserRole(tx, m.Id, user.Id, mappedRole); err != nil {
				c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("OAuth callback: sync mapped role: %w", err))
				return
			}
		}
	}

	jwt, err := services.GenerateToken(user.Id, user.Email)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("OAuth callback: generate JWT: %w", err))
		return
	}

	target := fmt.Sprintf("%s/auth/callback#token=%s&needsSetup=%t",
		strings.TrimRight(config.Config.AppBaseURL, "/"),
		url.QueryEscape(jwt),
		needsSetup,
	)
	c.Redirect(http.StatusSeeOther, target)
}

// oauthLoginProvesEmail decides whether this login records the account's email
// as proved. The provider must vouch for the address, and the account must have
// no password: a password account may have been registered by someone else
// before its owner signed in with SSO and was linked to it by email, and that
// person's password would keep working.
func oauthLoginProvesEmail(provider string, rawData map[string]interface{}, user *models.User) bool {
	return user.Password == "" && services.OAuthEmailVerified(provider, rawData)
}

func (a oauthController) findOrCreateUser(c *gin.Context, provider string, gothUser goth.User) (*models.User, error) {
	tracewayTx := db.GetTx(c)

	user, err := transactional.UserRepository.FindByOAuth(tracewayTx, provider, gothUser.UserID)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("OAuth callback: lookup by provider: %w", err))
		return nil, err
	}
	if user != nil {
		return user, nil
	}

	existing, err := transactional.UserRepository.FindByEmailIgnoreCase(tracewayTx, gothUser.Email)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("OAuth callback: lookup by email: %w", err))
		return nil, err
	}

	if existing != nil {
		// Linking hands this login the existing account, so the provider must
		// vouch that the person controls the address. Otherwise anyone a provider
		// lets type an address (Entra ID sends no email_verified) would sign in as
		// that account. Logins already linked are found by provider identity above.
		if !services.OAuthEmailVerified(provider, gothUser.RawData) {
			a.redirectError(c, "oauth_email_unverified")
			return nil, errors.New("provider did not verify the email of an existing account")
		}
		if err := transactional.UserRepository.LinkOAuth(tracewayTx, existing.Id, provider, gothUser.UserID, gothUser.AvatarURL); err != nil {
			c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("OAuth callback: link provider: %w", err))
			return nil, err
		}
		return existing, nil
	}

	oidcAutoCreate := provider == "oidc" && services.OAuthService.OIDCAutoCreateEnabled()
	if config.Config.CloudMode != "true" && !oidcAutoCreate {
		hasOrg, err := transactional.OrganizationRepository.HasOrganizations(tracewayTx)
		if err != nil {
			c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("OAuth callback: count orgs: %w", err))
			return nil, err
		}
		if hasOrg {
			// An invited user who signs in with SSO instead of following the
			// emailed link gets an account, then picks the invitation up on
			// finish-setup. Only when the provider vouches for the address:
			// otherwise anyone the provider lets type an invited address would
			// get in.
			invited := false
			if services.OAuthEmailVerified(provider, gothUser.RawData) {
				invitations, err := pendingInvitationsFor(tracewayTx, gothUser.Email)
				if err != nil {
					c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("OAuth callback: load invitations: %w", err))
					return nil, err
				}
				invited = len(invitations) > 0
			}
			if !invited {
				a.redirectError(c, "invite_required")
				return nil, errors.New("invite required")
			}
		}
	}

	name := gothUser.Name
	if name == "" {
		name = gothUser.NickName
	}
	if name == "" {
		name = gothUser.Email
	}

	created, err := transactional.UserRepository.CreateOAuth(tracewayTx, gothUser.Email, name, provider, gothUser.UserID, gothUser.AvatarURL)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("OAuth callback: create user: %w", err))
		return nil, err
	}

	return created, nil
}

func (a oauthController) FinishSetup(c *gin.Context) {
	var request finishOAuthSetupRequest
	if err := c.ShouldBindJSON(&request); err != nil {
		middleware.RejectBindError(c, err, "Invalid request body")
		return
	}

	wantsProject := request.ProjectName != "" || request.Framework != ""
	if wantsProject && (request.ProjectName == "" || request.Framework == "") {
		c.JSON(http.StatusBadRequest, gin.H{"error": "projectName and framework must be provided together"})
		return
	}
	if wantsProject && !validFrameworks[request.Framework] {
		c.JSON(http.StatusBadRequest, gin.H{"error": invalidFrameworkMessage})
		return
	}

	userId := middleware.GetUserId(c)
	if userId == 0 {
		c.AbortWithStatus(http.StatusUnauthorized)
		return
	}

	tx := db.GetTx(c)

	user, err := transactional.UserRepository.FindById(tx, userId)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("FinishSetup: load user: %w", err))
		return
	}
	if user == nil {
		c.AbortWithStatus(http.StatusUnauthorized)
		return
	}

	memberships, err := transactional.OrganizationRepository.FindByUserIdWithRoles(tx, user.Id)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("FinishSetup: load memberships: %w", err))
		return
	}
	if len(memberships) > 0 {
		c.JSON(http.StatusConflict, gin.H{"error": "Setup already complete"})
		return
	}

	if config.Config.CloudMode != "true" {
		hasOrg, err := transactional.OrganizationRepository.HasOrganizations(tx)
		if err != nil {
			c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("FinishSetup: count orgs: %w", err))
			return
		}
		if hasOrg {
			c.JSON(http.StatusConflict, gin.H{"error": "An organization already exists. Please ask an admin to invite you."})
			return
		}
	}

	org, err := transactional.OrganizationRepository.Create(tx, request.OrganizationName, request.Timezone)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("FinishSetup: create org: %w", err))
		return
	}

	if _, err := transactional.OrganizationRepository.AddUser(tx, org.Id, user.Id, "owner"); err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("FinishSetup: add user to org: %w", err))
		return
	}

	if err := runPostRegistrationHooks(c, tx, org, user); err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("FinishSetup: post-registration hook: %w", err))
		return
	}

	var projectWithUrl *models.ProjectWithBackendUrl
	if wantsProject {
		project, err := transactional.ProjectRepository.CreateWithOrganization(tx, request.ProjectName, request.Framework, org.Id)
		if err != nil {
			c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("FinishSetup: create project: %w", err))
			return
		}
		if err := PopulateDashboardsOnCreate(tx, project, &user.Id); err != nil {
			c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("FinishSetup: create default dashboards: %w", err))
			return
		}

		middleware.OnCommit(c, func() { cache.ProjectCache.AddProject(project) })
		projectWithUrl = project.ToProjectWithBackendUrl()
	}

	token, err := services.GenerateToken(user.Id, user.Email)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("FinishSetup: regenerate token: %w", err))
		return
	}

	projects, err := transactional.ProjectRepository.FindAllWithBackendUrlByUserId(tx, user.Id)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("FinishSetup: load projects: %w", err))
		return
	}

	organizations, err := transactional.OrganizationRepository.FindByUserIdWithRoles(tx, user.Id)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("FinishSetup: load orgs: %w", err))
		return
	}

	withInstanceUrl(c, append(projects, projectWithUrl)...)
	c.JSON(http.StatusCreated, &models.RegisterResponse{
		Token:         token,
		User:          user.ToResponse(),
		Project:       projectWithUrl,
		Projects:      projects,
		Organizations: organizations,
	})
}

func (a oauthController) redirectError(c *gin.Context, code string) {
	target := fmt.Sprintf("%s/login?error=%s", strings.TrimRight(config.Config.AppBaseURL, "/"), url.QueryEscape(code))
	c.Redirect(http.StatusSeeOther, target)
}

func (a oauthController) resolveOIDCOrg(tx *sql.Tx, rawData map[string]interface{}) (*models.Organization, error) {
	if claim := services.OAuthService.OIDCOrgClaim(); claim != "" {
		if val, ok := rawData[claim]; ok {
			if orgName, ok := val.(string); ok && orgName != "" {
				org, err := transactional.OrganizationRepository.FindByName(tx, orgName)
				if err != nil {
					return nil, err
				}
				if org != nil {
					return org, nil
				}
			}
		}
	}
	return transactional.OrganizationRepository.FindFirst(tx)
}

func externalToGothProvider(provider string) string {
	if provider == "oidc" {
		return "openid-connect"
	}
	return provider
}

var OAuthController = oauthController{}
