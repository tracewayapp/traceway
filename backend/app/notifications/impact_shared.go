package notifications

import (
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"maps"
	"slices"
	"strings"
	"sync"
	"time"

	"github.com/google/uuid"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry"
)

const minImpactThreshold = 0.25

type impactScoreConfig struct {
	MinRequests int `json:"minRequests"`
}

type impactMessageBuilder func(endpoint string, score float64, reason string, projectName string) Message

type impactEndpointData struct {
	endpoint     string
	impact       float64
	totalCount   uint64
	p99          float64
	offsetMs     uint32
	satisfied    uint64
	tolerating   uint64
	bad          uint64
	clientErrors uint64
}

// impactLevel is what an impact rule keeps in its state row: the endpoints that
// were at its level when it was last evaluated, sorted. All instances compare against
// it, so each crossing is reported once, by whichever instance swaps it.
type impactLevel struct {
	Endpoints []string `json:"endpoints"`
}

type cachedImpact struct {
	endpoints  []impactEndpointData
	computedAt time.Time
}

var (
	impactCacheMu sync.Mutex
	impactCache   = make(map[string]cachedImpact)
)

// maxClockDifference is how far the clocks of two instances may be apart.
const maxClockDifference = 10 * time.Second

// getImpactEndpoints reuses a scan the other impact rules of the project made,
// unless it is older than after. A rule passes the time of its stored state:
// comparing that to a scan from before another instance stored it would take
// the crossing that instance just reported back out, and report it again later.
func getImpactEndpoints(ctx context.Context, projectId uuid.UUID, minRequests int, after time.Time) ([]impactEndpointData, error) {
	key := fmt.Sprintf("%s:%d", projectId.String(), minRequests)

	impactCacheMu.Lock()
	cached, ok := impactCache[key]
	impactCacheMu.Unlock()
	if ok && time.Since(cached.computedAt) < 30*time.Second && cached.computedAt.After(after) {
		return cached.endpoints, nil
	}

	computedAt := time.Now()
	endpoints, err := computeImpactEndpoints(ctx, projectId, minRequests)
	if err != nil {
		return nil, err
	}

	impactCacheMu.Lock()
	for k, v := range impactCache {
		if time.Since(v.computedAt) > 5*time.Minute {
			delete(impactCache, k)
		}
	}
	impactCache[key] = cachedImpact{endpoints: endpoints, computedAt: computedAt}
	impactCacheMu.Unlock()

	return endpoints, nil
}

func evaluateImpactScore(ctx context.Context, rule *models.NotificationRule, projectId uuid.UUID, threshold float64, buildMsg impactMessageBuilder) (*EvalResult, error) {
	var cfg impactScoreConfig
	if err := json.Unmarshal(rule.Config, &cfg); err != nil {
		return nil, fmt.Errorf("invalid impact_score config: %w", err)
	}
	if cfg.MinRequests <= 0 {
		cfg.MinRequests = 50
	}

	state, err := loadRuleState(ctx, rule.Id)
	if err != nil {
		return nil, err
	}
	var known impactLevel
	hasBaseline := json.Unmarshal([]byte(state.Detail), &known) == nil

	endpoints, err := getImpactEndpoints(ctx, projectId, cfg.MinRequests, state.UpdatedAt.Add(maxClockDifference))
	if err != nil {
		return nil, err
	}

	current := make(map[string]impactEndpointData)
	for _, e := range endpoints {
		if e.impact >= threshold {
			// Compared with the names in the stored JSON, which is valid UTF-8.
			current[strings.ToValidUTF8(e.endpoint, "\uFFFD")] = e
		}
	}
	names := slices.Sorted(maps.Keys(current))
	encoded, err := json.Marshal(impactLevel{Endpoints: names})
	if err != nil {
		return nil, err
	}
	next := string(encoded)
	store := swapRuleDetail(rule.Id, state, next)

	var crossed []string
	if hasBaseline {
		for _, name := range names {
			if _, found := slices.BinarySearch(known.Endpoints, name); !found {
				crossed = append(crossed, name)
			}
		}
	}
	if len(crossed) == 0 {
		if next != state.Detail {
			err = storeQuietly(ctx, rule, store)
		}
		return &EvalResult{Fired: false}, err
	}

	projectName := getProjectName(ctx, projectId)
	messages := make([]Message, 0, len(crossed))
	for _, name := range crossed {
		data := current[name]
		reason := telemetry.ComputeImpactReason(
			name, data.totalCount, data.satisfied, data.tolerating,
			data.bad, data.clientErrors, data.p99, data.offsetMs,
		)
		messages = append(messages, buildMsg(name, data.impact, reason, projectName))
	}
	return &EvalResult{Fired: true, Messages: messages, guard: store}, nil
}

// storeQuietly stores what an evaluation without an alert found, unless the
// rule's condition was edited meanwhile: the edit reset the state, and the first
// scan of the new condition has to find no baseline.
func storeQuietly(ctx context.Context, rule *models.NotificationRule, store dispatchGuard) error {
	_, err := db.ExecuteTransactionContext(ctx, func(tx *sql.Tx) (bool, error) {
		current, err := lockEvaluatedRule(tx, rule.Id, rule.RuleType, rule.ChannelId, rule.Config)
		if err != nil || current.outdated {
			return false, err
		}
		return store(tx, current)
	})
	return err
}

func evaluateImpactScoreCritical(ctx context.Context, rule *models.NotificationRule, projectId uuid.UUID) (*EvalResult, error) {
	return evaluateImpactScore(ctx, rule, projectId, 0.75, buildImpactScoreCriticalMessage)
}

func evaluateImpactScoreHigh(ctx context.Context, rule *models.NotificationRule, projectId uuid.UUID) (*EvalResult, error) {
	return evaluateImpactScore(ctx, rule, projectId, 0.50, buildImpactScoreHighMessage)
}

func evaluateImpactScoreMedium(ctx context.Context, rule *models.NotificationRule, projectId uuid.UUID) (*EvalResult, error) {
	return evaluateImpactScore(ctx, rule, projectId, minImpactThreshold, buildImpactScoreMediumMessage)
}
