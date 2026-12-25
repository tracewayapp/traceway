package controllers

import (
	"database/sql"
	"errors"
	"net/http"
	"strings"
	"unicode/utf8"

	"github.com/gin-gonic/gin"
	"github.com/google/uuid"

	"github.com/tracewayapp/traceway/backend/v2/app/cache"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
)

const maxBatchProjects = 20

type BatchProjectInput struct {
	Name      string `json:"name"`
	Framework string `json:"framework"`
}

type BatchProjectResult struct {
	Project *models.Project
	Status  string
	// UploadTokenAdded marks an existing project that got its first upload token from this batch.
	UploadTokenAdded bool
}

type batchValidationError struct{ Message string }

func (e *batchValidationError) Error() string { return e.Message }

type projectReadonlyError struct{ Message string }

func (e *projectReadonlyError) Error() string { return e.Message }

func validateProjectName(name string) string {
	nameLen := utf8.RuneCountInString(name)
	if nameLen < 1 || nameLen > 100 {
		return "Project name must be between 1 and 100 characters"
	}
	if !projectNameRegex.MatchString(name) {
		return "Project name can only contain letters, numbers, spaces, hyphens, and underscores"
	}
	return ""
}

// ValidateNewProject answers with the message the create endpoints would, or "" when the project is valid.
func ValidateNewProject(name, framework string) string {
	if msg := validateProjectName(name); msg != "" {
		return msg
	}
	if !validFrameworks[framework] {
		return invalidFrameworkMessage
	}
	return ""
}

const invalidFrameworkMessage = "Framework must be one of: gin, fiber, chi, fasthttp, stdlib, custom, react, svelte, vuejs, nextjs, nestjs, express, remix, jquery, react-native, hono, cloudflare, opentelemetry, symfony, laravel, django, flutter, android, ios"

func batchCreateProjects(tx *sql.Tx, orgId int, createdBy int, inputs []BatchProjectInput) ([]BatchProjectResult, error) {
	if len(inputs) == 0 {
		return nil, &batchValidationError{"At least one project is required"}
	}
	if len(inputs) > maxBatchProjects {
		return nil, &batchValidationError{"At most 20 projects per request"}
	}

	for i := range inputs {
		inputs[i].Name = strings.TrimSpace(inputs[i].Name)
		if msg := validateProjectName(inputs[i].Name); msg != "" {
			return nil, &batchValidationError{msg}
		}
		if !validFrameworks[inputs[i].Framework] {
			traceway.CaptureMessage("Invalid framework received in batch create: " + inputs[i].Framework)
			return nil, &batchValidationError{invalidFrameworkMessage}
		}
	}

	existing, err := transactional.ProjectRepository.FindByOrganizationId(tx, orgId)
	if err != nil {
		return nil, err
	}
	byName := make(map[string]*models.Project, len(existing))
	for _, p := range existing {
		byName[p.Name] = p
	}

	results := make([]BatchProjectResult, 0, len(inputs))
	for _, input := range inputs {
		if project, ok := byName[input.Name]; ok {
			if project.Framework != input.Framework {
				return nil, &batchValidationError{Message: "Project " + input.Name + " already exists with framework " + project.Framework + "; requested " + input.Framework}
			}
			role, err := transactional.ProjectRepository.GetEffectiveRole(tx, project.Id, createdBy)
			if err != nil {
				return nil, err
			}
			if role == "" || role == "readonly" {
				return nil, &projectReadonlyError{Message: "Your role in project " + input.Name + " is read-only"}
			}
			added := false
			if project.SourceMapToken == nil && models.FrameworkUploadsBuildArtifacts(project.Framework) {
				token, changed, err := transactional.EnsureSourceMapToken(tx, project.Id)
				if err != nil {
					return nil, err
				}
				project.SourceMapToken = &token
				added = changed
			}
			results = append(results, BatchProjectResult{Project: project, Status: "existing", UploadTokenAdded: added})
			continue
		}

		if ProjectLimitHook != nil {
			if err := ProjectLimitHook(tx, orgId); err != nil {
				return nil, err
			}
		}

		project, err := transactional.ProjectRepository.CreateWithOrganization(tx, input.Name, input.Framework, orgId)
		if err != nil {
			return nil, err
		}
		if err := populateDefaultDashboards(tx, project, &createdBy); err != nil {
			return nil, err
		}
		byName[project.Name] = project
		results = append(results, BatchProjectResult{Project: project, Status: "created"})
	}
	return results, nil
}

type BatchProjectResponseItem struct {
	Id             uuid.UUID `json:"id"`
	Name           string    `json:"name"`
	Framework      string    `json:"framework"`
	Token          string    `json:"token"`
	SourceMapToken *string   `json:"sourceMapToken,omitempty"`
	BackendUrl     string    `json:"backendUrl"`
	Status         string    `json:"status"`
}

func toBatchProjectResponse(ctx *gin.Context, results []BatchProjectResult) []BatchProjectResponseItem {
	url := instanceUrl(ctx)
	items := make([]BatchProjectResponseItem, 0, len(results))
	for _, r := range results {
		items = append(items, BatchProjectResponseItem{
			Id:             r.Project.Id,
			Name:           r.Project.Name,
			Framework:      r.Project.Framework,
			Token:          r.Project.Token,
			SourceMapToken: r.Project.SourceMapToken,
			BackendUrl:     url,
			Status:         r.Status,
		})
	}
	return items
}

func cacheCreatedProjectsOnCommit(ctx *gin.Context, results []BatchProjectResult) {
	created := []*models.Project{}
	withUploadToken := []*models.Project{}
	for _, r := range results {
		if r.Status == "created" {
			created = append(created, r.Project)
		} else if r.UploadTokenAdded {
			withUploadToken = append(withUploadToken, r.Project)
		}
	}
	if len(created) == 0 && len(withUploadToken) == 0 {
		return
	}
	middleware.OnCommit(ctx, func() {
		for _, p := range created {
			cache.ProjectCache.AddProject(p)
		}
		for _, p := range withUploadToken {
			cache.ProjectCache.UpdateSourceMapToken(p.Id, *p.SourceMapToken)
		}
	})
}

func respondBatchCreateError(ctx *gin.Context, err error) {
	var validationErr *batchValidationError
	if errors.As(err, &validationErr) {
		ctx.JSON(http.StatusUnprocessableEntity, gin.H{"error": validationErr.Message})
		return
	}
	var readonlyErr *projectReadonlyError
	if errors.As(err, &readonlyErr) {
		ctx.JSON(http.StatusForbidden, gin.H{"error": readonlyErr.Message})
		return
	}
	var limitErr *LimitExceededError
	if errors.As(err, &limitErr) {
		ctx.JSON(http.StatusUnprocessableEntity, gin.H{"error": limitErr.Message})
		return
	}
	ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("batch create projects: %w", err))
}

type BatchCreateProjectsRequest struct {
	OrganizationId int                 `json:"organizationId" binding:"required"`
	Projects       []BatchProjectInput `json:"projects" binding:"required"`
}

func (p projectController) BatchCreateProjects(ctx *gin.Context) {
	var request BatchCreateProjectsRequest
	if err := ctx.ShouldBindJSON(&request); err != nil {
		middleware.RejectBindError(ctx, err, "Invalid request body")
		return
	}

	tx := db.GetTx(ctx)
	if !requireOrgWrite(ctx, tx, request.OrganizationId) {
		return
	}

	results, err := batchCreateProjects(tx, request.OrganizationId, middleware.GetUserId(ctx), request.Projects)
	if err != nil {
		respondBatchCreateError(ctx, err)
		return
	}

	cacheCreatedProjectsOnCommit(ctx, results)
	ctx.JSON(http.StatusCreated, gin.H{"projects": toBatchProjectResponse(ctx, results)})
}
