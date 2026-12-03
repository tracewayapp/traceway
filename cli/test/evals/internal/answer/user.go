package answer

import (
	"regexp"
	"sync"

	"github.com/tracewayapp/traceway/cli/test/evals/internal/catalog"
)

// User answers the coding tool's questions from a case's scripted rules: the
// first rule whose regexp matches the question wins, a default rule matches
// anything, and with no rule the user has nothing to add.
type User struct {
	Rules []catalog.UserRule

	mu   sync.Mutex
	used map[int]bool
}

// Answer picks the scripted reply for a question.
func (u *User) Answer(q string) string {
	u.mu.Lock()
	defer u.mu.Unlock()
	if u.used == nil {
		u.used = map[int]bool{}
	}
	for i, r := range u.Rules {
		if r.Once && u.used[i] {
			continue
		}
		if r.Match != "" {
			re, err := regexp.Compile("(?is)" + r.Match)
			if err != nil || !re.MatchString(q) {
				continue
			}
			u.used[i] = true
			return r.Reply
		}
		if r.Default != "" {
			u.used[i] = true
			return r.Default
		}
	}
	return "I don't have anything to add. Please continue."
}
