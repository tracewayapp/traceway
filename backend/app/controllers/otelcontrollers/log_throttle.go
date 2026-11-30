package otelcontrollers

import (
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/clientlogs"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/monitoring"
	collogspb "go.opentelemetry.io/proto/otlp/collector/logs/v1"
	logspb "go.opentelemetry.io/proto/otlp/logs/v1"
)

func throttleLogs(project *models.Project, projectID uuid.UUID, ip string, req *collogspb.ExportLogsServiceRequest) (int, *models.ExceptionStackTrace) {
	client := clientlogs.IsClient(project)
	count := 0
	var priorityCounts [3]int
	for _, resource := range req.ResourceLogs {
		for _, scope := range resource.ScopeLogs {
			count += len(scope.LogRecords)
			if !client {
				continue
			}
			for _, record := range scope.LogRecords {
				priorityCounts[logPriority(record)]++
			}
		}
	}
	monitoring.RecordLogsReceived(count)
	if !client {
		return 0, nil
	}
	limiter := clientlogs.Default()
	acceptedOrdinary, acceptedPriority, flag, saturated := limiter.Admit(projectID, ip, priorityCounts[2], priorityCounts[0]+priorityCounts[1], time.Now())
	dropped := count - acceptedOrdinary - acceptedPriority
	monitoring.RecordLogsDropped(dropped, saturated)
	if dropped == 0 {
		return 0, nil
	}
	lifecycle := min(acceptedPriority, priorityCounts[0])
	budgets := [3]int{lifecycle, acceptedPriority - lifecycle, acceptedOrdinary}
	var review *models.ExceptionStackTrace
	for _, resource := range req.ResourceLogs {
		for _, scope := range resource.ScopeLogs {
			kept := scope.LogRecords[:0]
			for _, record := range scope.LogRecords {
				priority := logPriority(record)
				if budgets[priority] > 0 {
					budgets[priority]--
					kept = append(kept, record)
					continue
				}
				if flag && review == nil {
					attrs := extractAttributes(resource.GetResource().GetAttributes())
					if attrs == nil {
						attrs = map[string]string{}
					}
					for k, v := range extractAttributes(record.GetAttributes()) {
						attrs[k] = v
					}
					row := limiter.Review(projectID, ip, dropped, sessionIdFrom(record.GetAttributes(), resource.GetResource().GetAttributes()), attrs)
					review = &row
				}
			}
			// Clear the tail so rejected payloads can be collected before storage finishes.
			clear(scope.LogRecords[len(kept):])
			scope.LogRecords = kept
		}
	}
	return dropped, review
}

// Lifecycle and exception events share OTLP's log transport. They are admitted from an allowance of their own, so
// ordinary logs cannot use their room up, and lifecycle events come before exceptions when a batch exceeds it.
func logPriority(record *logspb.LogRecord) int {
	name := record.GetEventName()
	if name == "" {
		name = getStringAttribute(record.GetAttributes(), attrEventName)
	}
	switch name {
	case eventSessionStart, eventSessionEnd, eventSessionUpdate:
		return 0
	case eventException:
		return 1
	default:
		return 2
	}
}
