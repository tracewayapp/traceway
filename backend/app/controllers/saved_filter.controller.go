package controllers

import (
	"encoding/json"
	"net/http"
	"net/url"
	"slices"
	"strconv"
	"strings"
	"unicode/utf8"

	"github.com/gin-gonic/gin"
	"github.com/google/uuid"

	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
)

type savedFilterController struct{}

var SavedFilterController = savedFilterController{}

// savedFilterPageParams lists, per page, the URL params a saved filter keeps.
// Anything else in the submitted query (the project id, a stray param) is
// dropped, so applying a filter never moves the user to another project.
var savedFilterPageParams = map[string]map[string]bool{
	"logs": {
		"filterOrder": true,
		"serviceOp":   true, "scopeOp": true, "traceIdOp": true, "spanIdOp": true, "bodyOp": true,
		"preset": true, "from": true, "to": true,
		"search": true, "searchType": true, "minSeverity": true,
		"service": true, "traceId": true, "spanId": true, "scopeName": true, "body": true,
		"field": true, "attr": true,
		"chart": true, "chartView": true, "chartAgg": true,
	},
	"spans": {
		"filterOrder": true,
		"serviceOp":   true, "kindOp": true, "statusOp": true, "traceIdOp": true,
		"preset": true, "from": true, "to": true,
		"name": true, "service": true, "kind": true, "status": true,
		"minMs": true, "maxMs": true, "trace": true,
		"field": true, "attr": true,
		"chart": true, "chartView": true, "chartAgg": true,
	},
}

// The remaining project pages use the same ordered chip format, even when
// the page has no URL representation. Only the current page can apply them.
var savedChipPages = map[string][]string{
	"ai-traces":            {"text", "rootFilter"},
	"ai-conversations":     {"text", "flagged", "model", "tool", "userId"},
	"ai-users":             {"text"},
	"dashboards":           {"release", "os", "country", "server"},
	"endpoints":            {"text", "methodFilter", "rootFilter"},
	"endpoint-traces":      {"text", "@"},
	"issues":               {"text", "searchType"},
	"monitors":             {"text", "type"},
	"monitor-results":      {"result"},
	"post-mortems":         {"text", "tags"},
	"notification-history": {"text"},
	"on-call-pages":        {"status"},
	"profiles":             {"text"},
	"profile-labels":       {"@"},
	"sessions":             {"text", "ruleId", "triggerId", "@"},
	"slos":                 {"text", "kind"},
	"tasks":                {"text", "rootFilter"},
	"visitor-paths":        {"@"},
}

type savedChip struct {
	Kind  string `json:"kind"`
	Key   string `json:"key"`
	Value string `json:"value"`
	Op    string `json:"op,omitempty"`
}

func canonicalChips(fields []string, values []string) ([]string, error) {
	invalid := savedFilterError("Invalid condition for this page")
	seen := map[string]bool{}
	chips := make([]string, 0, len(values))
	for _, raw := range values {
		var chip savedChip
		if json.Unmarshal([]byte(raw), &chip) != nil || strings.TrimSpace(chip.Key) == "" {
			return nil, invalid
		}
		key := chip.Key
		switch chip.Kind {
		case "attr":
			key = "@"
			switch chip.Op {
			case "=", "!=", "~=", "!~=":
			case "?=", "!?=":
				if chip.Value != "" {
					return nil, invalid
				}
			default:
				return nil, invalid
			}
		case "text", "field":
			if (chip.Kind == "text") != (key == "text") || key == "@" || chip.Op != "" || strings.TrimSpace(chip.Value) == "" || seen[key] {
				return nil, invalid
			}
			seen[key] = true
		default:
			return nil, invalid
		}
		if !slices.Contains(fields, key) {
			return nil, invalid
		}
		encoded, err := json.Marshal(chip)
		if err != nil {
			return nil, invalid
		}
		chips = append(chips, string(encoded))
	}
	return chips, nil
}

const (
	maxSavedFiltersPerPage    = 100
	maxSavedFilterNameLength  = 100
	maxSavedFilterQueryLength = 8 * 1024
)

type savedFilterCreateRequest struct {
	Visibility string `json:"visibility"`
	Page       string `json:"page"`
	Name       string `json:"name"`
	Query      string `json:"query"`
}

type savedFilterUpdateRequest struct {
	Visibility *string `json:"visibility"`
	Name       *string `json:"name"`
	Query      *string `json:"query"`
}

type savedFilterError string

func (e savedFilterError) Error() string { return string(e) }

func validSavedFilterPage(page string) bool {
	return savedFilterPageParams[page] != nil || savedChipPages[page] != nil
}

func savedFilterName(raw string) (string, error) {
	name := strings.TrimSpace(raw)
	if name == "" {
		return "", savedFilterError("Name is required")
	}
	if utf8.RuneCountInString(name) > maxSavedFilterNameLength {
		return "", savedFilterError("Name must be at most 100 characters")
	}
	return name, nil
}

// canonicalSavedFilterQuery keeps the params the page knows, in a stable order.
func canonicalSavedFilterQuery(page, raw string) (string, error) {
	values, err := url.ParseQuery(strings.TrimPrefix(strings.TrimSpace(raw), "?"))
	if err != nil {
		return "", savedFilterError("Query is not a valid URL query string")
	}
	allowed := savedFilterPageParams[page]
	kept := url.Values{}
	if fields, ok := savedChipPages[page]; ok && len(values["chip"]) > 0 {
		chips, err := canonicalChips(fields, values["chip"])
		if err != nil {
			return "", err
		}
		kept["chip"] = chips
	}
	for key, list := range values {
		if !allowed[key] {
			continue
		}
		for _, v := range list {
			if v != "" {
				kept.Add(key, v)
			}
		}
	}
	if len(kept) == 0 || (len(kept) == 1 && kept.Has("filterOrder")) {
		return "", savedFilterError("There is nothing to save: add a filter, a search or a chart first")
	}
	query := kept.Encode()
	if len(query) > maxSavedFilterQueryLength {
		return "", savedFilterError("These filters are too long to save (at most 8 KB)")
	}
	return query, nil
}

func savedFilterProjectId(c *gin.Context) (uuid.UUID, bool) {
	projectId, err := middleware.GetProjectId(c)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("RequireProjectAccess middleware must be applied: %w", err))
		return uuid.Nil, false
	}
	return projectId, true
}

func savedFilterIdParam(c *gin.Context) (int, bool) {
	id, err := strconv.Atoi(c.Param("id"))
	if err != nil {
		c.JSON(http.StatusBadRequest, gin.H{"error": "Invalid saved filter id"})
		return 0, false
	}
	return id, true
}

// Personal writes are user preferences. Only shared mutations need the
// project's effective write role. Never trust a client-supplied owner ID.
func canWriteSavedFilter(c *gin.Context, projectId uuid.UUID, ownerId *int) bool {
	userId := middleware.GetUserId(c)
	if ownerId != nil {
		if *ownerId == userId && userId != 0 {
			return true
		}
		c.JSON(http.StatusNotFound, gin.H{"error": "Saved filter not found"})
		return false
	}
	role, err := transactional.ProjectRepository.GetEffectiveRole(db.GetTx(c), projectId, userId)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("failed to resolve effective role: %w", err))
		return false
	}
	if role == "" || role == "readonly" {
		c.JSON(http.StatusForbidden, gin.H{"error": "Project write access is required for shared filters"})
		return false
	}
	return true
}

func savedFilterGroup(items []*models.SavedFilterListItem, ownerId *int) []*models.SavedFilterListItem {
	// List already limits personal rows to the caller.
	return slices.DeleteFunc(items, func(item *models.SavedFilterListItem) bool {
		return (item.OwnerId == nil) != (ownerId == nil)
	})
}

// savedFilterNameTaken compares case-insensitively, so "Slow requests" and "slow requests"
// cannot both appear in the menu.
func savedFilterNameTaken(existing []*models.SavedFilterListItem, name string, exceptId int) bool {
	for _, f := range existing {
		if f.Id != exceptId && strings.EqualFold(f.Name, name) {
			return true
		}
	}
	return false
}

func (savedFilterController) List(c *gin.Context) {
	projectId, ok := savedFilterProjectId(c)
	if !ok {
		return
	}
	page := c.Query("page")
	if !validSavedFilterPage(page) {
		c.JSON(http.StatusBadRequest, gin.H{"error": "Unsupported saved filter page"})
		return
	}
	filters, err := transactional.SavedFilterRepository.List(db.GetTx(c), projectId, page, middleware.GetUserId(c))
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("failed to list saved filters: %w", err))
		return
	}
	if filters == nil {
		filters = []*models.SavedFilterListItem{}
	}
	c.JSON(http.StatusOK, gin.H{"data": filters})
}

func (savedFilterController) Create(c *gin.Context) {
	projectId, ok := savedFilterProjectId(c)
	if !ok {
		return
	}
	var req savedFilterCreateRequest
	if err := c.ShouldBindJSON(&req); err != nil {
		middleware.RejectBindError(c, err, "Invalid request body")
		return
	}
	if !validSavedFilterPage(req.Page) {
		c.JSON(http.StatusUnprocessableEntity, gin.H{"error": "Unsupported saved filter page"})
		return
	}
	userId := middleware.GetUserId(c)
	var ownerId *int
	switch req.Visibility {
	case "personal":
		ownerId = &userId
	case "", "shared": // Older clients saved project filters without a visibility.
	default:
		c.JSON(http.StatusUnprocessableEntity, gin.H{"error": "Visibility must be personal or shared"})
		return
	}
	if !canWriteSavedFilter(c, projectId, ownerId) {
		return
	}
	name, err := savedFilterName(req.Name)
	if err != nil {
		c.JSON(http.StatusUnprocessableEntity, gin.H{"error": err.Error()})
		return
	}
	query, err := canonicalSavedFilterQuery(req.Page, req.Query)
	if err != nil {
		c.JSON(http.StatusUnprocessableEntity, gin.H{"error": err.Error()})
		return
	}
	tx := db.GetTx(c)
	existing, err := transactional.SavedFilterRepository.List(tx, projectId, req.Page, userId)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("failed to list saved filters: %w", err))
		return
	}
	existing = savedFilterGroup(existing, ownerId)
	if len(existing) >= maxSavedFiltersPerPage {
		c.JSON(http.StatusUnprocessableEntity, gin.H{"error": "A page can have at most 100 filters in this group"})
		return
	}
	if savedFilterNameTaken(existing, name, 0) {
		c.JSON(http.StatusUnprocessableEntity, gin.H{"error": "A saved filter with this name already exists"})
		return
	}
	now := ruleTimestamp()
	filter := &models.SavedFilter{
		ProjectId: projectId,
		OwnerId:   ownerId,
		Page:      req.Page,
		Name:      name,
		Query:     query,
		CreatedBy: &userId,
		CreatedAt: now,
		UpdatedAt: now,
	}
	id, err := transactional.SavedFilterRepository.Create(tx, filter)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("failed to create saved filter: %w", err))
		return
	}
	filter.Id = id
	c.JSON(http.StatusCreated, filter)
}

func (savedFilterController) Update(c *gin.Context) {
	projectId, ok := savedFilterProjectId(c)
	if !ok {
		return
	}
	id, ok := savedFilterIdParam(c)
	if !ok {
		return
	}
	var req savedFilterUpdateRequest
	if err := c.ShouldBindJSON(&req); err != nil {
		middleware.RejectBindError(c, err, "Invalid request body")
		return
	}
	tx := db.GetTx(c)
	filter, err := transactional.SavedFilterRepository.Find(tx, projectId, id, middleware.GetUserId(c))
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("failed to load saved filter: %w", err))
		return
	}
	if filter == nil {
		c.JSON(http.StatusNotFound, gin.H{"error": "Saved filter not found"})
		return
	}
	if !canWriteSavedFilter(c, projectId, filter.OwnerId) {
		return
	}
	if req.Visibility != nil {
		c.JSON(http.StatusUnprocessableEntity, gin.H{"error": "Save a new filter to change visibility"})
		return
	}
	if req.Name != nil {
		name, err := savedFilterName(*req.Name)
		if err != nil {
			c.JSON(http.StatusUnprocessableEntity, gin.H{"error": err.Error()})
			return
		}
		existing, err := transactional.SavedFilterRepository.List(tx, projectId, filter.Page, middleware.GetUserId(c))
		if err != nil {
			c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("failed to list saved filters: %w", err))
			return
		}
		if savedFilterNameTaken(savedFilterGroup(existing, filter.OwnerId), name, filter.Id) {
			c.JSON(http.StatusUnprocessableEntity, gin.H{"error": "A saved filter with this name already exists"})
			return
		}
		filter.Name = name
	}
	if req.Query != nil {
		query, err := canonicalSavedFilterQuery(filter.Page, *req.Query)
		if err != nil {
			c.JSON(http.StatusUnprocessableEntity, gin.H{"error": err.Error()})
			return
		}
		filter.Query = query
	}
	filter.UpdatedAt = ruleTimestamp()
	if err := transactional.SavedFilterRepository.Update(tx, filter); err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("failed to update saved filter: %w", err))
		return
	}
	c.JSON(http.StatusOK, filter)
}

func (savedFilterController) Delete(c *gin.Context) {
	projectId, ok := savedFilterProjectId(c)
	if !ok {
		return
	}
	id, ok := savedFilterIdParam(c)
	if !ok {
		return
	}
	tx := db.GetTx(c)
	filter, err := transactional.SavedFilterRepository.Find(tx, projectId, id, middleware.GetUserId(c))
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("failed to load saved filter: %w", err))
		return
	}
	if filter == nil {
		c.JSON(http.StatusNotFound, gin.H{"error": "Saved filter not found"})
		return
	}
	if !canWriteSavedFilter(c, projectId, filter.OwnerId) {
		return
	}
	if err := transactional.SavedFilterRepository.Delete(tx, filter); err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("failed to delete saved filter: %w", err))
		return
	}
	c.JSON(http.StatusOK, gin.H{})
}
