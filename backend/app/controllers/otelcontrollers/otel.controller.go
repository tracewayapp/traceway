package otelcontrollers

import (
	"context"
	"encoding/json"
	"fmt"
	"github.com/tracewayapp/traceway/backend/v2/app/clientlogs"
	"github.com/tracewayapp/traceway/backend/v2/app/clientmetrics"
	"net/http"
	"slices"
	"strings"
	"sync"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/captureprogress"
	"github.com/tracewayapp/traceway/backend/v2/app/hooks"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/monitoring"
	"github.com/tracewayapp/traceway/backend/v2/app/profiling"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
	"github.com/tracewayapp/traceway/backend/v2/app/services"
	"github.com/tracewayapp/traceway/backend/v2/app/storage"
	"github.com/tracewayapp/traceway/backend/v2/app/symbolicator/ios"
	"github.com/tracewayapp/traceway/backend/v2/app/symbolicator/sourcemap/jsstack"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
)

func msSince(t time.Time) float64 {
	return float64(time.Since(t).Microseconds()) / 1000.0
}

func otelSymbolicateJs(existingProject *models.Project, projectId uuid.UUID, ctx context.Context, stackTrace, language, scopeName string, debugIds map[string]string) string {
	if !isJsTelemetry(language, scopeName) {
		return stackTrace
	}
	canonical, _ := jsstack.Canonicalize(stackTrace)
	if existingProject == nil || existingProject.SourceMapToken == nil {
		return canonical
	}
	return services.ResolveStackTrace(ctx, projectId, canonical, debugIds)
}

func otelSymbolicateAndroid(existingProject *models.Project, projectId uuid.UUID, ctx context.Context, stackTrace, language, proguardUuid string) string {
	if !isAndroidLanguage(language) {
		return stackTrace
	}
	if existingProject == nil || existingProject.SourceMapToken == nil {
		return stackTrace
	}
	return services.ResolveAndroidStackTrace(ctx, projectId, stackTrace, proguardUuid)
}

// otelSymbolicateDart resolves an obfuscated Flutter build's trace against the project's uploaded symbols, the
// same as the native report protocol does. A readable trace passes through untouched.
func otelSymbolicateDart(existingProject *models.Project, projectId uuid.UUID, ctx context.Context, stackTrace, language string) string {
	if !isDartLanguage(language) {
		return stackTrace
	}
	if existingProject == nil || existingProject.SourceMapToken == nil {
		return stackTrace
	}
	return services.ResolveDartStackTrace(ctx, projectId, stackTrace)
}

// otelSymbolicateIos resolves an iOS trace, the binary-image offsets the iOS SDK writes for errors and crashes,
// against the project's uploaded dSYMs, the same as the native report protocol does. A trace without such frames
// passes through untouched.
func otelSymbolicateIos(existingProject *models.Project, projectId uuid.UUID, ctx context.Context, stackTrace, language string) string {
	if !ios.IsIOSLanguage(language) {
		return stackTrace
	}
	if existingProject == nil || existingProject.SourceMapToken == nil {
		return stackTrace
	}
	return services.ResolveIOSStackTrace(ctx, projectId, stackTrace)
}

type otelController struct{}

var traceStore = struct {
	spans      func([]models.OtelSpan) shared.SpanInsert
	endpoints  func(context.Context, []models.Endpoint) error
	tasks      func(context.Context, []models.Task) error
	exceptions func(context.Context, []models.ExceptionStackTrace) error
	aiTraces   func(context.Context, []models.AiTrace) error
}{
	spans:      telemetry.OtelSpanRepository.PrepareInsert,
	endpoints:  telemetry.EndpointRepository.InsertAsync,
	tasks:      telemetry.TaskRepository.InsertAsync,
	exceptions: telemetry.ExceptionStackTraceRepository.InsertAsync,
	aiTraces:   telemetry.AiTraceRepository.InsertAsync,
}

type traceWrite struct {
	stage, table string
	run          func() error
	err          error
}

// runTraceWrites returns once every write has finished, and records on the request span when each one did.
func runTraceWrites(c *gin.Context, start time.Time, writes []traceWrite) {
	var wg sync.WaitGroup
	for i := range writes {
		write := &writes[i]
		wg.Go(func() {
			defer func() {
				if r := recover(); r != nil {
					write.err = traceway.NewStackTraceErrorf("panic while storing %s: %v", write.stage, r)
				}
			}()
			write.err = write.run()
			traceway.SetAttribute(c, "ingest.traces."+write.table+".store_ms", fmt.Sprintf("%.1f", msSince(start)))
		})
	}
	wg.Wait()
}

func abortIngestStorage(c *gin.Context, stage string, err error) {
	status := http.StatusInternalServerError
	if telemetry.IsTransientStorageError(err) {
		status = http.StatusServiceUnavailable
		c.Header("Retry-After", "2")
	}
	c.AbortWithError(status, traceway.NewStackTraceErrorf("error inserting OTEL %s: %w", stage, err))
}

var OtelController = otelController{}

func (o otelController) ExportTraces(c *gin.Context) {
	monitoring.IngestStarted()
	defer monitoring.IngestFinished()

	projectId, err := middleware.GetProjectId(c)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("UseClientAuth middleware must be applied: %w", err))
		return
	}
	var project *models.Project
	if projectAsAny, exists := c.Get(middleware.ProjectContextKey); exists {
		if p, ok := projectAsAny.(*models.Project); ok {
			project = p
		}
	}

	orgId := 0
	hasOrg := project != nil && project.OrganizationId != nil
	if hasOrg {
		orgId = *project.OrganizationId
		traceway.SetAttribute(c, "organization_id", fmt.Sprintf("%d", orgId))
	}
	perm := hooks.IngestPermission{Exceptions: true, Data: true, Replay: true}
	if hasOrg {
		perm = hooks.IngestPermissionFor(orgId)
	}
	req, bodyBytes, err := decodeTraceRequest(c)
	if err != nil {
		writeDecodeError(c, err)
		return
	}

	convertStart := time.Now()
	result := convertTraces(c, project, projectId, req)
	endpoints, tasks, exceptions := result.Endpoints, result.Tasks, result.Exceptions
	aiTraces, aiConversations := result.AiTraces, result.AiConversations
	canonicalSpans := result.Spans
	if !perm.Data {
		canonicalSpans = nil
	}
	var droppedHealthchecks map[string]bool
	endpoints, droppedHealthchecks = services.FilterHealthchecks(project, endpoints, exceptions)
	if len(droppedHealthchecks) > 0 {
		retained := make(map[string]bool)
		for _, endpoint := range endpoints {
			retained[services.SpanKey(endpoint.TraceId, endpoint.SpanId)] = true
		}
		for _, task := range tasks {
			retained[services.SpanKey(task.TraceId, task.SpanId)] = true
		}
		for _, ai := range aiTraces {
			retained[services.SpanKey(ai.TraceId, ai.SpanId)] = true
		}
		canonicalSpans = services.DropSpanSubtrees(canonicalSpans, func(span models.OtelSpan) (string, string, string) {
			return span.TraceId, span.SpanId, span.ParentSpanId
		}, droppedHealthchecks, retained)
		monitoring.RecordHealthchecksDropped(monitoring.SignalTraces, len(droppedHealthchecks))
	}

	if !perm.Data {
		endpoints = nil
		tasks = nil
		aiTraces = nil
		aiConversations = nil
	}
	if !perm.Exceptions {
		exceptions = nil
	}
	if hasOrg && (!perm.Data || !perm.Exceptions) {
		monitoring.RecordRateLimited(orgId)
	}

	convertMs := msSince(convertStart)

	// Preparing the span insert encodes the spans, which store_ms has always counted.
	insertStart := time.Now()
	spanInsert := traceStore.spans(canonicalSpans)
	if len(spanInsert.Rejected) > 0 {
		rejected := make(map[shared.SpanOwner]bool, len(spanInsert.Rejected))
		for _, span := range spanInsert.Rejected {
			rejected[span] = true
		}
		hasRejectedSource := func(traceId, spanId string) bool {
			return rejected[shared.SpanOwner{ProjectId: projectId, TraceId: traceId, SpanId: spanId}]
		}
		endpoints = slices.DeleteFunc(endpoints, func(row models.Endpoint) bool { return hasRejectedSource(row.TraceId, row.SpanId) })
		tasks = slices.DeleteFunc(tasks, func(row models.Task) bool { return hasRejectedSource(row.TraceId, row.SpanId) })
		exceptions = slices.DeleteFunc(exceptions, func(row models.ExceptionStackTrace) bool { return hasRejectedSource(row.TraceId, row.SpanId) })
		aiTraces = slices.DeleteFunc(aiTraces, func(row models.AiTrace) bool { return hasRejectedSource(row.TraceId, row.SpanId) })
		storedConversations := map[string]bool{}
		for _, row := range aiTraces {
			storedConversations[row.StorageKey] = true
		}
		aiConversations = slices.DeleteFunc(aiConversations, func(row aiTraceConversation) bool { return !storedConversations[row.StorageKey] })
	}

	// Every write waits for its own async-insert flush, so they run at the same time rather than one after another.
	// A failed write does not keep the others out: the retry stores the rows that did land a second time, as a retry
	// already does for every projection, and span reads deduplicate.
	var droppedSpans []shared.SpanOwner
	writes := []traceWrite{
		{stage: "spans", table: "spans", run: func() (err error) { droppedSpans, err = spanInsert.Write(c); return err }},
		{stage: "endpoints", table: "endpoints", run: func() error { return traceStore.endpoints(c, endpoints) }},
		{stage: "tasks", table: "tasks", run: func() error { return traceStore.tasks(c, tasks) }},
		{stage: "exceptions", table: "exceptions", run: func() error { return traceStore.exceptions(c, exceptions) }},
	}
	if len(aiTraces) > 0 {
		writes = append(writes, traceWrite{stage: "ai traces", table: "ai_traces", run: func() error { return traceStore.aiTraces(c, aiTraces) }})
	}
	runTraceWrites(c, insertStart, writes)
	notStored := slices.Concat(spanInsert.Rejected, droppedSpans)

	if writes[0].err == nil {
		rejectedSpans := make(map[shared.SpanOwner]bool, len(notStored))
		for _, owner := range notStored {
			rejectedSpans[owner] = true
		}
		captureMetadata := []string{}
		for _, span := range canonicalSpans {
			if !rejectedSpans[shared.SpanOwner{ProjectId: projectId, TraceId: span.TraceId, SpanId: span.SpanId}] && span.OTLP != nil {
				if ids := getStringAttribute(span.OTLP.Attributes, "traceway.capture.ids"); ids != "" {
					captureMetadata = append(captureMetadata, ids)
				}
			}
		}
		markCaptureDataReceived(projectId, captureMetadata)
	}

	// The conversation payloads are read through the AI trace rows, so they are written whenever those rows were.
	if len(aiTraces) > 0 && writes[len(writes)-1].err == nil && len(aiConversations) > 0 {
		convs := aiConversations
		go func() {
			defer traceway.Recover()

			for _, conv := range convs {
				if err := storage.Store.Write(context.Background(), conv.StorageKey, conv.Content); err != nil {
					traceway.CaptureException(fmt.Errorf("failed to write AI trace conversation (key=%s): %w", conv.StorageKey, err))
				}
			}
		}()
	}

	for _, write := range writes {
		if write.err != nil {
			abortIngestStorage(c, write.stage, write.err)
			return
		}
	}

	insertMs := msSince(insertStart)
	totalSize := len(endpoints) + len(tasks) + len(canonicalSpans) + len(exceptions) + len(aiTraces)
	monitoring.RecordIngestBatch(c, monitoring.SignalTraces, "traces", convertMs, insertMs, totalSize, bodyBytes)

	var exceptionHashes []string
	for _, ex := range exceptions {
		exceptionHashes = append(exceptionHashes, ex.ExceptionHash)
	}

	var aiTraceInfos []hooks.AiTraceInfo
	for _, at := range aiTraces {
		aiTraceInfos = append(aiTraceInfos, hooks.AiTraceInfo{
			TraceName:      at.TraceName,
			TotalCost:      at.TotalCost,
			ConversationId: at.ConversationId,
			UserId:         at.UserId,
			Flagged:        at.Flagged,
			FlaggedTerms:   at.FlaggedTerms,
		})
	}

	if hasOrg {
		ev := hooks.ReportEvent{
			OrganizationId: orgId,
			ProjectId:      projectId,
			AiTraces:       aiTraceInfos,
		}
		if perm.Data {
			ev.EndpointCount = len(endpoints)
			ev.TaskCount = len(tasks)
			ev.TelemetryBytes = bodyBytes
		}
		if perm.Exceptions {
			ev.ErrorCount = len(exceptions)
			ev.ExceptionHashes = exceptionHashes
			ev.Exceptions = exceptions
		}
		hooks.BroadcastReport(ev)
	}

	writeTraceResponse(c, result.InvalidSpanIDs, int64(len(notStored)))
}

func (o otelController) ExportMetrics(c *gin.Context) {
	monitoring.IngestStarted()
	defer monitoring.IngestFinished()

	projectId, err := middleware.GetProjectId(c)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("UseClientAuth middleware must be applied: %w", err))
		return
	}

	orgId := 0
	hasOrg := false
	var clientProject *models.Project
	if project, exists := c.Get(middleware.ProjectContextKey); exists {
		if p, ok := project.(*models.Project); ok {
			clientProject = p
			if p.OrganizationId != nil {
				orgId = *p.OrganizationId
				hasOrg = true
				traceway.SetAttribute(c, "organization_id", fmt.Sprintf("%d", orgId))
			}
		}
	}
	perm := hooks.IngestPermission{Exceptions: true, Data: true, Replay: true}
	if hasOrg {
		perm = hooks.IngestPermissionFor(orgId)
	}

	if clientlogs.IsClient(clientProject) {
		o.exportClientMetrics(c, projectId, orgId, hasOrg, perm)
		return
	}

	req, bodyBytes, err := decodeMetricsRequest(c, maxBodySize)
	if err != nil {
		writeDecodeError(c, err)
		return
	}

	convertStart := time.Now()
	result := convertMetricPoints(projectId, req)
	convertMs := msSince(convertStart)

	if !perm.Data {
		result.Points = nil
		result.Entries = nil
		result.Histograms = nil
		if hasOrg {
			monitoring.RecordRateLimited(orgId)
		}
	}

	insertMs := 0.0
	if len(result.Points) > 0 {
		insertStart := time.Now()
		if err := telemetry.MetricPointRepository.InsertAsync(c, result.Points); err != nil {
			abortIngestStorage(c, "metric points", err)
			return
		}
		insertMs = msSince(insertStart)

		if len(result.Entries) > 0 {
			go services.AutoRegisterMetricsWithUnits(context.WithoutCancel(c.Request.Context()), projectId, result.Entries)
		}
	}

	// After the write that can answer 503: the exporter sends the request again, and histograms added to
	// memory by the failed attempt would be counted twice.
	if len(result.Histograms) > 0 {
		now := time.Now()
		for _, h := range result.Histograms {
			services.ClientMetrics().AddSeriesHistogram(projectId, h.Name, h.At, h.Tags, h.Hist, h.Cumulative, now)
		}
		if len(result.Points) == 0 && len(result.Entries) > 0 {
			go services.AutoRegisterMetricsWithUnits(context.WithoutCancel(c.Request.Context()), projectId, result.Entries)
		}
	}

	monitoring.RecordIngestBatch(c, monitoring.SignalMetrics, "metric_points", convertMs, insertMs, len(result.Points), bodyBytes)

	if hasOrg && perm.Data {
		hooks.BroadcastReport(hooks.ReportEvent{
			OrganizationId: orgId,
			ProjectId:      projectId,
			TelemetryBytes: bodyBytes,
		})
	}

	writeMetricsResponse(c)
}

// exportClientMetrics takes the metrics of a browser or mobile project. Nothing is
// written here: the samples are merged into the in-memory cells and the request
// ends, so the cost of a request does not depend on storage and storage does not
// see one write per client.
func (o otelController) exportClientMetrics(c *gin.Context, projectId uuid.UUID, orgId int, hasOrg bool, perm hooks.IngestPermission) {
	req, bodyBytes, err := decodeMetricsRequest(c, clientmetrics.MaxBodyBytes)
	if err != nil {
		writeDecodeError(c, err)
		return
	}
	if !perm.Data {
		if hasOrg {
			monitoring.RecordRateLimited(orgId)
		}
		writeMetricsResponse(c)
		return
	}

	start := time.Now()
	result := services.ClientMetrics().IngestOTLP(projectId, req, services.ClientOf(c.GetHeader, c.ClientIP()), start)
	monitoring.RecordIngestBatch(c, monitoring.SignalMetrics, "metric_histograms", msSince(start), 0, result.Accepted, bodyBytes)

	if hasOrg {
		hooks.BroadcastReport(hooks.ReportEvent{
			OrganizationId: orgId,
			ProjectId:      projectId,
			TelemetryBytes: bodyBytes,
		})
	}
	writeMetricsResponse(c)
}

func (o otelController) ExportLogs(c *gin.Context) {
	monitoring.IngestStarted()
	defer monitoring.IngestFinished()

	projectId, err := middleware.GetProjectId(c)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("UseClientAuth middleware must be applied: %w", err))
		return
	}
	var existingProject *models.Project
	orgId := 0
	hasOrg := false
	if project, exists := c.Get(middleware.ProjectContextKey); exists {
		if p, ok := project.(*models.Project); ok {
			existingProject = p
			if p.OrganizationId != nil {
				orgId = *p.OrganizationId
				hasOrg = true
				traceway.SetAttribute(c, "organization_id", fmt.Sprintf("%d", orgId))
			}
		}
	}
	perm := hooks.IngestPermission{Exceptions: true, Data: true, Replay: true}
	if hasOrg {
		perm = hooks.IngestPermissionFor(orgId)
	}

	req, bodyBytes, err := decodeLogsRequest(c)
	if err != nil {
		writeDecodeError(c, err)
		return
	}

	droppedLogs, review := throttleLogs(existingProject, projectId, c.ClientIP(), req)
	convertStart := time.Now()
	result := convertLogs(c, existingProject, projectId, c.ClientIP(), req)
	records, sessions, exceptions := result.Records, result.Sessions, result.Exceptions
	convertMs := msSince(convertStart)
	if review != nil {
		exceptions = append(exceptions, *review)
	}

	if !perm.Data {
		records = nil
	}
	if !perm.Exceptions {
		exceptions = nil
	}
	if hasOrg && (!perm.Data || !perm.Exceptions) {
		monitoring.RecordRateLimited(orgId)
	}

	insertStart := time.Now()
	// Every write that can fail runs in the order that makes a retried export harmless. The reasons are an
	// upsert, so they go before the log records, which a second attempt would store twice.
	if err := telemetry.StoreSessionRecordingReasons(c, records); err != nil {
		abortIngestStorage(c, "session recording reasons", err)
		return
	}
	if len(records) > 0 {
		if err := telemetry.LogRecordRepository.InsertAsync(c, records); err != nil {
			abortIngestStorage(c, "log records", err)
			return
		}
	}
	monitoring.RecordLogsAccepted(len(records))
	if len(sessions) > 0 {
		if err := telemetry.SessionRepository.Upsert(c, sessions); err != nil {
			abortIngestStorage(c, "sessions", err)
			return
		}
	}
	// Exceptions go last: a failure before them is retried by the exporter, and a retry must not find them written.
	captureMetadata := []string{}
	for _, record := range records {
		if strings.HasPrefix(record.LogAttributes["event.name"], "traceway.capture.") {
			continue
		}
		if ids := record.LogAttributes["traceway.capture.ids"]; ids != "" {
			captureMetadata = append(captureMetadata, ids)
		}
	}
	markCaptureDataReceived(projectId, captureMetadata)

	if len(exceptions) > 0 {
		if err := telemetry.ExceptionStackTraceRepository.InsertAsync(c, exceptions); err != nil {
			abortIngestStorage(c, "exceptions", err)
			return
		}
	}
	insertMs := msSince(insertStart)

	if perm.Data && len(result.Observations) > 0 {
		// Into memory only, and only once nothing above can still answer 503: a retried export would
		// observe the same events again.
		now, client := time.Now(), services.ClientOf(c.GetHeader, c.ClientIP())
		for _, observation := range result.Observations {
			services.ClientMetrics().ObserveEvent(projectId, observation.Name, observation.Value, observation.At, observation.Resource, observation.Attrs, client, now)
		}
	}

	monitoring.RecordIngestBatch(c, monitoring.SignalLogs, "log_records", convertMs, insertMs, len(records), bodyBytes)

	if hasOrg && (perm.Data || len(exceptions) > 0) {
		ev := hooks.ReportEvent{
			OrganizationId: orgId,
			ProjectId:      projectId,
		}
		if perm.Data {
			ev.TelemetryBytes = bodyBytes
		}
		if perm.Exceptions {
			ev.ErrorCount = len(exceptions)
			ev.Exceptions = exceptions
			for _, ex := range exceptions {
				ev.ExceptionHashes = append(ev.ExceptionHashes, ex.ExceptionHash)
			}
		}
		hooks.BroadcastReport(ev)
	}

	writeLogsResponse(c, droppedLogs)
}

func (o otelController) ExportProfiles(c *gin.Context) {
	monitoring.IngestStarted()
	defer monitoring.IngestFinished()

	projectId, err := middleware.GetProjectId(c)
	if err != nil {
		c.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("UseClientAuth middleware must be applied: %w", err))
		return
	}

	var project *models.Project
	if projectAsAny, exists := c.Get(middleware.ProjectContextKey); exists {
		if p, ok := projectAsAny.(*models.Project); ok {
			project = p
		}
	}
	if project != nil && project.OrganizationId != nil {
		traceway.SetAttribute(c, "organization_id", fmt.Sprintf("%d", *project.OrganizationId))
	}

	payload, bodyBytes, err := decodeProfilesPayload(c)
	if err != nil {
		writeDecodeError(c, err)
		return
	}

	var labelAllowlist []string
	if project != nil {
		labelAllowlist = project.ProfileLabelAllowlist
	}

	convertStart := time.Now()
	decoded, err := profiling.OTLPDecoder{}.Decode(profiling.IngestContext{
		ProjectId:      projectId,
		ReceivedAt:     time.Now().UTC(),
		LabelAllowlist: profiling.NewLabelAllowSet(labelAllowlist),
	}, payload)
	if err != nil {
		c.JSON(http.StatusBadRequest, gin.H{"error": err.Error()})
		return
	}
	stacks, samples, profiles := profiling.BuildRows(projectId, decoded)
	convertMs := msSince(convertStart)

	insertStart := time.Now()
	if err := telemetry.ProfileRepository.InsertStacksAsync(c, stacks); err != nil {
		c.AbortWithError(500, traceway.NewStackTraceErrorf("error inserting OTEL profiling stacks: %w", err))
		return
	}
	if err := telemetry.ProfileRepository.InsertSamplesAsync(c, samples); err != nil {
		c.AbortWithError(500, traceway.NewStackTraceErrorf("error inserting OTEL profiling samples: %w", err))
		return
	}
	if err := telemetry.ProfileRepository.InsertProfilesAsync(c, profiles); err != nil {
		c.AbortWithError(500, traceway.NewStackTraceErrorf("error inserting OTEL profiles: %w", err))
		return
	}
	insertMs := msSince(insertStart)

	monitoring.RecordIngestBatch(c, monitoring.SignalProfiles, "profiling_samples", convertMs, insertMs, len(samples), bodyBytes)

	writeProfilesResponse(c)
}

func markCaptureDataReceived(projectId uuid.UUID, metadata []string) {
	ids := map[uuid.UUID]bool{}
	for _, raw := range metadata {
		if raw == "" || len(raw) > 4096 {
			continue
		}
		var values []string
		if json.Unmarshal([]byte(raw), &values) != nil {
			continue
		}
		for _, value := range values {
			if len(ids) >= 20 {
				break
			}
			if id, err := uuid.Parse(value); err == nil {
				ids[id] = true
			}
		}
	}
	for id := range ids {
		captureprogress.Mark(projectId, id, captureprogress.Received)
	}
}
