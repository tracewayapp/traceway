package models

import (
	"strings"
	"testing"
	"unicode/utf8"
)

func TestRulePageDedupKeyIsStorableAndKeepsTokensApart(t *testing.T) {
	if got := RulePageDedupKey(5, "GET /a"); got != "5|GET /a" {
		t.Errorf("a plain token must keep its key, or open pages would not match: %q", got)
	}
	seen := map[string]string{}
	for _, token := range []string{"ab", "a\x00b", "a\xffb", "a\xfeb", "a\uFFFDb", strings.Repeat("x", 400), strings.Repeat("x", 401)} {
		key := RulePageDedupKey(5, token)
		if len(key) > 300 || !utf8.ValidString(key) || strings.ContainsRune(key, 0) {
			t.Errorf("PostgreSQL would refuse the key of %q: %q", token, key)
		}
		if other, taken := seen[key]; taken {
			t.Errorf("%q and %q share the key %q", token, other, key)
		}
		seen[key] = token
	}
}
