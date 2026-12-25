package notifications

import (
	"context"
	"fmt"
	"strings"
	"sync"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
)

func ruleStatePrefix(ruleId int) string {
	return fmt.Sprintf("%d:", ruleId)
}

func errorDedupKey(ruleId int, hash string) string {
	return ruleStatePrefix(ruleId) + hash
}

func aiCostDedupKey(ruleId int, traceName string) string {
	return ruleStatePrefix(ruleId) + "ai_cost:" + traceName
}

func aiConversationCostDedupKey(ruleId int, conversationId string) string {
	return ruleStatePrefix(ruleId) + "ai_conv_cost:" + conversationId
}

func aiFlaggedContentDedupKey(ruleId int, subject string) string {
	return ruleStatePrefix(ruleId) + "ai_flagged:" + subject
}

func metricSeriesDedupKey(ruleId int, groupKey string) string {
	return ruleStatePrefix(ruleId) + "metric_series:" + groupKey
}

// ClearRuleState forgets what this instance remembers about a rule. The caller
// deletes the state all instances share.
func ClearRuleState(ruleId int) {
	prefix := ruleStatePrefix(ruleId)
	dedup.mu.Lock()
	for k := range dedup.seen {
		if strings.HasPrefix(k, prefix) {
			delete(dedup.seen, k)
		}
	}
	dedup.mu.Unlock()
}

// dedupTracker spares an instance the work of an alert it knows to be cooling
// down. For on-ingest rules it decides nothing: claimCooldown does, for all
// instances. For a grouped metric rule it is all that holds back a series
// without an open alert (see transitionMetricSeries), so each instance does.
type dedupTracker struct {
	mu   sync.RWMutex
	seen map[string]time.Time
}

var dedup = &dedupTracker{seen: make(map[string]time.Time)}

func (m *dedupTracker) isDuplicate(key string, cooldown time.Duration) bool {
	m.mu.RLock()
	defer m.mu.RUnlock()
	last, ok := m.seen[key]
	return ok && time.Since(last) < cooldown
}

func (m *dedupTracker) record(key string) {
	m.recordAt(key, time.Now())
}

func (m *dedupTracker) recordAt(key string, at time.Time) {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.seen[key] = at
}

func (m *dedupTracker) purgeExpired(maxAge time.Duration) {
	m.mu.Lock()
	defer m.mu.Unlock()
	now := time.Now()
	for k, t := range m.seen {
		if now.Sub(t) > maxAge {
			delete(m.seen, k)
		}
	}
}

func startDedupPurger(ctx context.Context) {
	go func() {
		defer traceway.Recover()

		ticker := time.NewTicker(10 * time.Minute)
		defer ticker.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case <-ticker.C:
				dedup.purgeExpired(24 * time.Hour)
			}
		}
	}()
}
