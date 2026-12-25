package controllers

import (
	"context"
	"errors"
	"fmt"
	"math"
	"net/http"
	"slices"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
	"golang.org/x/sync/errgroup"
)

// organizationExploreController serves the organization's Logs, Traces and Service Map: the project pages'
// data read across every project of the organization, or the ones the request names.
type organizationExploreController struct{}

var OrganizationExploreController = organizationExploreController{}

const (
	orgExploreTimeout = 25 * time.Second
	// A page of logs or traces is found by sorting everything before it, so how deep one can page is bounded.
	orgExploreMaxRows             = 10_000
	orgExploreTooSlow             = "This took too long to read. Narrow the time range or add a filter."
	orgExploreUnknownProject      = "One of the projects does not belong to this organization."
	orgExploreTooDeep             = "Only the first %d rows can be paged; narrow the time range or add a filter"
	orgExploreInvalidDurationText = "Duration limits must be non-negative and fit within 292 years."
)

// orgExploreProjects lists the projects a request reads: the ones it names, or all of them. It answers the request
// itself and returns false when it must stop.
func orgExploreProjects(ctx *gin.Context, requested []uuid.UUID) ([]*models.Project, []uuid.UUID, bool) {
	projects, err := orgOverviewProjects(ctx, middleware.GetOrganizationId(ctx))
	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("failed to list organization projects: %w", err))
		return nil, nil, false
	}
	if len(requested) > 0 {
		for _, id := range requested {
			if !slices.ContainsFunc(projects, func(project *models.Project) bool { return project.Id == id }) {
				ctx.JSON(http.StatusUnprocessableEntity, gin.H{"error": orgExploreUnknownProject})
				return nil, nil, false
			}
		}
		projects = slices.DeleteFunc(projects, func(project *models.Project) bool { return !slices.Contains(requested, project.Id) })
	}
	ids := make([]uuid.UUID, len(projects))
	for i, project := range projects {
		ids[i] = project.Id
	}
	return projects, ids, true
}

func orgExploreFailed(ctx *gin.Context, queryCtx context.Context, what string, err error) {
	if errors.Is(err, context.DeadlineExceeded) || queryCtx.Err() != nil || telemetry.OtelSpanRepository.IsReadLimitError(err) {
		ctx.JSON(http.StatusUnprocessableEntity, gin.H{"error": orgExploreTooSlow})
		return
	}
	ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("failed to load organization %s: %w", what, err))
}

func orgExplorePageProblem(pagination PaginationParams) string {
	if pagination.Page > orgExploreMaxRows/pagination.PageSize {
		return fmt.Sprintf(orgExploreTooDeep, orgExploreMaxRows)
	}
	return ""
}

func orgExplorePagination(pagination PaginationParams, total int64) Pagination {
	page := buildPagination(pagination.Page, pagination.PageSize, int(total))
	page.TotalPages = min(page.TotalPages, int64(orgExploreMaxRows/pagination.PageSize))
	return page
}

type orgLogsRequest struct {
	Suggest    *shared.FilterSuggestion `json:"suggest,omitempty"`
	ProjectIds []uuid.UUID              `json:"projectIds"`
	LogFilterRequest
	SortDirection string           `json:"sortDirection"`
	Pagination    PaginationParams `json:"pagination" binding:"required"`
}

// logParams reads the shared log selection for the projects of the request, or answers it and returns false.
func (c organizationExploreController) logParams(ctx *gin.Context, projectIds []uuid.UUID, filter *LogFilterRequest) (telemetry.LogSearchParams, bool) {
	if filter.FromDate.IsZero() || filter.ToDate.IsZero() || filter.ToDate.Before(filter.FromDate) {
		ctx.JSON(http.StatusUnprocessableEntity, gin.H{"error": "The end of the range must not be before its start"})
		return telemetry.LogSearchParams{}, false
	}
	filter.WholeTrace = false
	params, ok := LogController.searchParams(ctx, uuid.Nil, filter)
	params.ProjectIds = projectIds
	return params, ok
}

func (c organizationExploreController) Logs(ctx *gin.Context) {
	var request orgLogsRequest
	if err := ctx.ShouldBindJSON(&request); err != nil {
		middleware.RejectBindError(ctx, err, "Invalid request body")
		return
	}
	if problem := orgExplorePageProblem(request.Pagination); problem != "" {
		ctx.JSON(http.StatusUnprocessableEntity, gin.H{"error": problem})
		return
	}
	_, projectIds, ok := orgExploreProjects(ctx, request.ProjectIds)
	if !ok {
		return
	}
	params, ok := c.logParams(ctx, projectIds, &request.LogFilterRequest)
	if !ok {
		return
	}
	if request.Suggest != nil {
		filterSuggestions(ctx, request.Suggest, request.FromDate, request.ToDate, func(queryCtx context.Context) ([]string, error) {
			// Without projects the query would fall back to the single project ID, which is not set here.
			if len(projectIds) == 0 {
				return []string{}, nil
			}
			return telemetry.LogRecordRepository.Suggest(queryCtx, params, *request.Suggest)
		})
		return
	}
	if len(projectIds) == 0 {
		ctx.JSON(http.StatusOK, PaginatedResponse[models.LogRecord]{Data: []models.LogRecord{}, Pagination: orgExplorePagination(request.Pagination, 0)})
		return
	}
	params.OrderBy, params.SortDirection = "timestamp", request.SortDirection
	params.Page, params.PageSize = request.Pagination.Page, request.Pagination.PageSize
	queryCtx, cancel := context.WithTimeout(ctx.Request.Context(), orgExploreTimeout)
	defer cancel()
	spanCtx, span := traceway.StartSpan(queryCtx, "searching organization logs")
	records, total, err := telemetry.LogRecordRepository.Search(spanCtx, params)
	span.End()
	if err != nil {
		orgExploreFailed(ctx, queryCtx, "logs", err)
		return
	}
	if records == nil {
		records = []models.LogRecord{}
	}
	ctx.JSON(http.StatusOK, PaginatedResponse[models.LogRecord]{Data: records, Pagination: orgExplorePagination(request.Pagination, total)})
}

type orgLogsHistogramRequest struct {
	ProjectIds []uuid.UUID `json:"projectIds"`
	LogFilterRequest
	MaxBuckets int `json:"maxBuckets"`
}

type orgLogsHistogramResponse struct {
	LogHistogramResponse
	ProjectCounts map[uuid.UUID]int64 `json:"projectCounts"`
}

// LogsHistogram charts the volume of the selected projects. projectCounts covers every project of the organization
// whatever the selection, since it labels the buttons that select one.
func (c organizationExploreController) LogsHistogram(ctx *gin.Context) {
	var request orgLogsHistogramRequest
	if err := ctx.ShouldBindJSON(&request); err != nil {
		middleware.RejectBindError(ctx, err, "Invalid request body")
		return
	}
	_, everyProject, ok := orgExploreProjects(ctx, nil)
	if !ok {
		return
	}
	selected := everyProject
	if len(request.ProjectIds) > 0 {
		if _, selected, ok = orgExploreProjects(ctx, request.ProjectIds); !ok {
			return
		}
	}
	params, ok := c.logParams(ctx, selected, &request.LogFilterRequest)
	if !ok {
		return
	}
	maxBuckets := request.MaxBuckets
	if maxBuckets == 0 {
		maxBuckets = shared.LogHistogramDefaultBuckets
	}
	maxBuckets = min(max(maxBuckets, shared.LogHistogramMinBuckets), shared.LogHistogramMaxBuckets)
	step := shared.LogHistogramStep(request.FromDate, request.ToDate, maxBuckets)
	var rows []shared.LogHistogramRow
	counts := map[uuid.UUID]int64{}
	queryCtx, cancel := context.WithTimeout(ctx.Request.Context(), orgExploreTimeout)
	defer cancel()
	if len(everyProject) > 0 {
		spanCtx, span := traceway.StartSpan(queryCtx, "charting organization logs")
		group, groupCtx := errgroup.WithContext(spanCtx)
		group.Go(func() (err error) {
			rows, err = telemetry.LogRecordRepository.Histogram(groupCtx, params, step)
			return err
		})
		group.Go(func() (err error) {
			all := params
			all.ProjectIds = everyProject
			counts, err = telemetry.LogRecordRepository.CountByProject(groupCtx, all)
			return err
		})
		err := group.Wait()
		span.End()
		if err != nil {
			orgExploreFailed(ctx, queryCtx, "log volume", err)
			return
		}
	}
	response := orgLogsHistogramResponse{ProjectCounts: counts}
	response.IntervalSeconds, response.Buckets = step, shared.BuildLogHistogram(request.FromDate, request.ToDate, step, rows)
	for _, bucket := range response.Buckets {
		response.Total += bucket.Total()
	}
	ctx.JSON(http.StatusOK, response)
}

type orgTracesRequest struct {
	ProjectIds []uuid.UUID `json:"projectIds"`
	FromDate   time.Time   `json:"fromDate"`
	ToDate     time.Time   `json:"toDate"`
	// Scope is "across" (the default) for traces that pass through at least two projects, or "all".
	Scope         string           `json:"scope"`
	Through       *uuid.UUID       `json:"throughProjectId"`
	Search        string           `json:"search"`
	ServiceName   string           `json:"serviceName"`
	TraceId       string           `json:"traceId"`
	Status        string           `json:"status"`
	MinDurationMs float64          `json:"minDurationMs"`
	MaxDurationMs float64          `json:"maxDurationMs"`
	OrderBy       string           `json:"orderBy"`
	Pagination    PaginationParams `json:"pagination" binding:"required"`
}

func orgExploreRangeProblem(from, to time.Time) string {
	switch {
	case from.IsZero() || to.IsZero():
		return "A time range is required."
	case to.Before(from):
		return "The end of the range must not be before its start"
	case to.Sub(from) > spanSearchMaxRange:
		return "The time range covers at most 31 days."
	}
	return ""
}

func (r orgTracesRequest) query() (shared.TraceListQuery, string) {
	limit := float64(math.MaxInt64) / float64(time.Millisecond)
	query := shared.TraceListQuery{
		From: r.FromDate, To: r.ToDate, AcrossProjects: r.Scope != "all", Through: r.Through, Search: r.Search, Service: r.ServiceName,
		TraceId: shared.NormalizeTraceId(r.TraceId), SlowestFirst: r.OrderBy == "duration", Page: r.Pagination.Page, PageSize: r.Pagination.PageSize,
	}
	switch {
	case !slices.Contains([]string{"", "across", "all"}, r.Scope):
		return query, "Unknown scope."
	case !slices.Contains([]string{"", "ok", "error"}, r.Status):
		return query, "Unknown status."
	case !slices.Contains([]string{"", "started", "duration"}, r.OrderBy):
		return query, "Unknown order."
	case query.TraceId != "" && !validTraceHex(query.TraceId):
		return query, "A trace ID is 32 hexadecimal characters."
	case r.MinDurationMs < 0 || r.MaxDurationMs < 0 || r.MinDurationMs >= limit || r.MaxDurationMs >= limit:
		return query, orgExploreInvalidDurationText
	case r.MaxDurationMs > 0 && r.MinDurationMs > r.MaxDurationMs:
		return query, "The maximum duration must be at least the minimum duration."
	}
	query.MinDuration = time.Duration(r.MinDurationMs * float64(time.Millisecond))
	query.MaxDuration = time.Duration(r.MaxDurationMs * float64(time.Millisecond))
	if r.Status != "" {
		failed := r.Status == "error"
		query.Failed = &failed
	}
	return query, orgExploreRangeProblem(r.FromDate, r.ToDate)
}

func (c organizationExploreController) Traces(ctx *gin.Context) {
	var request orgTracesRequest
	if err := ctx.ShouldBindJSON(&request); err != nil {
		middleware.RejectBindError(ctx, err, "Invalid request body")
		return
	}
	query, problem := request.query()
	if problem == "" {
		problem = orgExplorePageProblem(request.Pagination)
	}
	if problem != "" {
		ctx.JSON(http.StatusUnprocessableEntity, gin.H{"error": problem})
		return
	}
	_, projectIds, ok := orgExploreProjects(ctx, request.ProjectIds)
	if !ok {
		return
	}
	if request.Through != nil && !slices.Contains(projectIds, *request.Through) {
		ctx.JSON(http.StatusUnprocessableEntity, gin.H{"error": orgExploreUnknownProject})
		return
	}
	query.ProjectIds = projectIds
	queryCtx, cancel := context.WithTimeout(ctx.Request.Context(), orgExploreTimeout)
	defer cancel()
	spanCtx, span := traceway.StartSpan(queryCtx, "listing organization traces")
	traces, total, err := telemetry.OtelSpanRepository.ListTraces(spanCtx, query)
	span.End()
	if err != nil {
		orgExploreFailed(ctx, queryCtx, "traces", err)
		return
	}
	ctx.JSON(http.StatusOK, PaginatedResponse[shared.TraceListItem]{Data: traces, Pagination: orgExplorePagination(request.Pagination, total)})
}

type orgServiceMapRequest struct {
	ProjectIds []uuid.UUID `json:"projectIds"`
	FromDate   time.Time   `json:"fromDate"`
	ToDate     time.Time   `json:"toDate"`
}

func (c organizationExploreController) ServiceMap(ctx *gin.Context) {
	var request orgServiceMapRequest
	if err := ctx.ShouldBindJSON(&request); err != nil {
		middleware.RejectBindError(ctx, err, "Invalid request body")
		return
	}
	if problem := orgExploreRangeProblem(request.FromDate, request.ToDate); problem != "" {
		ctx.JSON(http.StatusUnprocessableEntity, gin.H{"error": problem})
		return
	}
	_, projectIds, ok := orgExploreProjects(ctx, request.ProjectIds)
	if !ok {
		return
	}
	queryCtx, cancel := context.WithTimeout(ctx.Request.Context(), orgExploreTimeout)
	defer cancel()
	spanCtx, span := traceway.StartSpan(queryCtx, "drawing organization service map")
	found, err := telemetry.OtelSpanRepository.ServiceMap(spanCtx, shared.ServiceMapQuery{ProjectIds: projectIds, From: request.FromDate, To: request.ToDate})
	span.End()
	if err != nil {
		orgExploreFailed(ctx, queryCtx, "service map", err)
		return
	}
	ctx.JSON(http.StatusOK, found)
}
