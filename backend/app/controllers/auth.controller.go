package controllers

import (
	"database/sql"
	"github.com/tracewayapp/traceway/backend/v2/app/cache"
	"github.com/tracewayapp/traceway/backend/v2/app/config"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
	"github.com/tracewayapp/traceway/backend/v2/app/services"
	"github.com/tracewayapp/traceway/backend/v2/app/services/authserver"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
	"net/http"

	"github.com/gin-gonic/gin"
)

var PostRegistrationHooks []func(tx *sql.Tx, org *models.Organization, user *models.User) error

// PostRegistrationRequestHooks run after PostRegistrationHooks, with the
// request that created the organization, for extensions that need its cookies
// or headers.
var PostRegistrationRequestHooks []func(c *gin.Context, tx *sql.Tx, org *models.Organization, user *models.User) error

// RunPostRegistrationHooks is exported for the companion (app/companion), which runs them for a
// server that is not written in Go.
func RunPostRegistrationHooks(c *gin.Context, tx *sql.Tx, org *models.Organization, user *models.User) error {
	for _, hook := range PostRegistrationHooks {
		if err := hook(tx, org, user); err != nil {
			return err
		}
	}
	for _, hook := range PostRegistrationRequestHooks {
		if err := hook(c, tx, org, user); err != nil {
			return err
		}
	}
	return nil
}

const passwordLoginDisabledMessage = "Password login is disabled. Please use SSO to sign in."

type authController struct{}

func (a authController) HasOrganizations(c *gin.Context) {
	tx := db.GetTx(c)
	hasOrganizations, err := transactional.OrganizationRepository.HasOrganizations(tx)

	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, err)
		return
	}

	c.JSON(http.StatusOK, gin.H{"hasOrganizations": hasOrganizations})
}

func (a authController) Login(c *gin.Context) {
	if config.Config.PasswordLoginDisabled() {
		c.JSON(http.StatusForbidden, gin.H{"error": passwordLoginDisabledMessage})
		return
	}

	var request models.LoginRequest
	if err := c.ShouldBindJSON(&request); err != nil {
		c.JSON(http.StatusUnauthorized, gin.H{"error": "Invalid email or password"})
		return
	}

	tx := db.GetTx(c)

	user, err := transactional.UserRepository.FindByEmail(tx, request.Email)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, err)
		return
	}
	if user == nil {
		c.JSON(http.StatusUnauthorized, gin.H{"error": "Invalid email or password"})
		return
	}

	if !services.CheckPassword(request.Password, user.Password) {
		c.JSON(http.StatusUnauthorized, gin.H{"error": "Invalid email or password"})
		return
	}

	response := &models.LoginResponse{User: user.ToResponse()}
	switch request.Scope {
	case "":
		response.Token, err = services.GenerateToken(user.Id, user.Email)
	case models.ScopeRead, models.ScopeWrite:
		// An agent login gets the device flow's short access token and a
		// refresh family, so logout revokes it like any CLI session.
		var set *models.TokenSetResponse
		set, err = authserver.IssueTokenSet(tx, user.Id, user.Email, passwordLoginClientID(request.Scope), request.Scope)
		if err == nil {
			response.Token, response.RefreshToken, response.ExpiresIn = set.AccessToken, set.RefreshToken, set.ExpiresIn
		}
	default:
		c.JSON(http.StatusBadRequest, gin.H{"error": "Unknown scope"})
		return
	}
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, err)
		return
	}

	projects, err := transactional.ProjectRepository.FindAllWithBackendUrlByUserId(tx, user.Id)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, err)
		return
	}

	organizations, err := transactional.OrganizationRepository.FindByUserIdWithRoles(tx, user.Id)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, err)
		return
	}

	withInstanceUrl(c, projects...)
	response.Projects = projects
	response.Organizations = organizations
	c.JSON(http.StatusOK, response)
}

func passwordLoginClientID(scope string) string {
	if scope == models.ScopeWrite {
		return "traceway-cli-write"
	}
	return "traceway-cli"
}

func (a authController) Register(c *gin.Context) {
	if config.Config.PasswordLoginDisabled() {
		c.JSON(http.StatusForbidden, gin.H{"error": passwordLoginDisabledMessage})
		return
	}

	var request models.RegisterRequest
	if err := c.ShouldBindJSON(&request); err != nil {
		middleware.RejectBindError(c, err, "Invalid request body")
		return
	}

	if services.TurnstileService.IsEnabled() {
		if err := services.TurnstileService.Verify(request.CaptchaToken, c.ClientIP()); err != nil {
			c.JSON(http.StatusBadRequest, gin.H{"error": err.Error()})
			return
		}
	}

	tx := db.GetTx(c)

	// if we're not in the cloud mode only a single organization is allowed
	if config.Config.CloudMode != "true" {
		hasOrganizations, err := transactional.OrganizationRepository.HasOrganizations(tx)

		if err != nil {
			c.AbortWithError(http.StatusInternalServerError, err)
			return
		}

		if hasOrganizations {
			c.JSON(http.StatusConflict, gin.H{"error": "You already have an Organization registered. Please use login."})
			return
		}
	}

	exists, err := transactional.UserRepository.EmailExists(tx, request.Email)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, err)
		return
	}
	if exists {
		c.JSON(http.StatusConflict, gin.H{"error": "Email already exists"})
		return
	}

	hashedPassword, err := services.HashPassword(request.Password)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, err)
		return
	}

	user, err := transactional.UserRepository.Create(tx, request.Email, request.Name, hashedPassword)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, err)
		return
	}

	org, err := transactional.OrganizationRepository.Create(tx, request.OrganizationName, request.Timezone)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, err)
		return
	}

	_, err = transactional.OrganizationRepository.AddUser(tx, org.Id, user.Id, "owner")
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, err)
		return
	}

	if err := RunPostRegistrationHooks(c, tx, org, user); err != nil {
		c.AbortWithError(http.StatusInternalServerError, err)
		return
	}

	wantsProject := request.ProjectName != "" || request.Framework != ""
	if wantsProject && (request.ProjectName == "" || request.Framework == "") {
		c.JSON(http.StatusBadRequest, gin.H{"error": "projectName and framework must be provided together"})
		return
	}

	var project *models.Project
	if wantsProject {
		if !validFrameworks[request.Framework] {
			traceway.CaptureMessage("Invalid framework received during registration: " + request.Framework)
			c.JSON(http.StatusBadRequest, gin.H{"error": invalidFrameworkMessage})
			return
		}

		project, err = transactional.ProjectRepository.CreateWithOrganization(tx, request.ProjectName, request.Framework, org.Id)
		if err != nil {
			c.AbortWithError(http.StatusInternalServerError, err)
			return
		}
		if err := PopulateDashboardsOnCreate(tx, project, &user.Id); err != nil {
			c.AbortWithError(http.StatusInternalServerError, err)
			return
		}
	}

	token, err := services.GenerateToken(user.Id, user.Email)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, err)
		return
	}

	projects, err := transactional.ProjectRepository.FindAllWithBackendUrlByUserId(tx, user.Id)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, err)
		return
	}

	var projectWithUrl *models.ProjectWithBackendUrl
	if project != nil {
		middleware.OnCommit(c, func() { cache.ProjectCache.AddProject(project) })
		projectWithUrl = project.ToProjectWithBackendUrl()
	}
	withInstanceUrl(c, append(projects, projectWithUrl)...)

	organizations, err := transactional.OrganizationRepository.FindByUserIdWithRoles(tx, user.Id)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, err)
		return
	}

	c.JSON(http.StatusCreated, &models.RegisterResponse{
		Token:         token,
		User:          user.ToResponse(),
		Project:       projectWithUrl,
		Projects:      projects,
		Organizations: organizations,
	})
}

func (a authController) LoginBundle(c *gin.Context) {
	tx := db.GetTx(c)

	userId := middleware.GetUserId(c)
	if userId == 0 {
		c.AbortWithStatus(http.StatusUnauthorized)
		return
	}

	user, err := transactional.UserRepository.FindById(tx, userId)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("LoginBundle: load user: %w", err))
		return
	}
	if user == nil {
		c.AbortWithStatus(http.StatusUnauthorized)
		return
	}

	projects, err := transactional.ProjectRepository.FindAllWithBackendUrlByUserId(tx, user.Id)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("LoginBundle: load projects: %w", err))
		return
	}

	organizations, err := transactional.OrganizationRepository.FindByUserIdWithRoles(tx, user.Id)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("LoginBundle: load orgs: %w", err))
		return
	}

	withInstanceUrl(c, projects...)
	c.JSON(http.StatusOK, &models.LoginResponse{
		User:          user.ToResponse(),
		Projects:      projects,
		Organizations: organizations,
	})
}

var AuthController = authController{}
