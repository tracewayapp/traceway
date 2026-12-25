package notifications

import (
	"context"
	"database/sql"
	"encoding/json"

	"github.com/tracewayapp/traceway/backend/v2/app/models"
)

// RulePager opens a rule's escalation page, or resolves it for a recovery
// message, inside the caller's transaction, so the page commits with the state
// that belongs to it: a rule's cooldown, a grouped metric rule's firing rows,
// or a monitor's transition. It reports whether a new page was opened (false =
// deduped into one already unresolved). It is implemented by the oncall package
// and registered from cmd/run.go, because oncall imports this package. wake
// starts the escalator after that commit.
type RulePager func(*sql.Tx, json.RawMessage, *models.NotificationRuleWithChannel, Message) (bool, error)

var rulePager RulePager
var wakeRulePager func()

func RegisterRulePager(pager RulePager, wake func()) {
	rulePager, wakeRulePager = pager, wake
}

// PageResolver auto-resolves the unresolved page a rule opened, identified by
// its rule-scoped dedup token, in a transaction of its own. SLO rules use it.
type PageResolver func(ctx context.Context, ruleId int, dedupToken string) error

var pageResolver PageResolver

func RegisterPageResolver(resolver PageResolver) {
	pageResolver = resolver
}
