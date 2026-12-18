//go:build telemetry_ch

package clickhouse

import (
	"testing"

	"github.com/tracewayapp/traceway/backend/v2/app/repositories/telemetry/shared"
)

func TestIsSingleToken(t *testing.T) {
	cases := map[string]bool{
		"timeout":                 true,
		"Error42":                 true,
		"":                        false,
		"sync_deal_stage_to_keap": false,
		"two words":               false,
		"a.b":                     false,
		"naïve":                   false,
	}
	for in, want := range cases {
		if got := isSingleToken(in); got != want {
			t.Errorf("isSingleToken(%q) = %v, want %v", in, got, want)
		}
	}
}

func TestBuildWhereSearchIsLiteral(t *testing.T) {
	cases := []struct {
		searchType, search, want string
	}{
		{"", "100% done", `%100\% done%`},
		{"", "user_id", `%user\_id%`},
		{"", `C:\temp`, `%C:\\temp%`},
		{"service", "billing_api", `%billing\_api%`},
	}
	for _, c := range cases {
		_, args := (&logRecordRepository{}).buildWhere(shared.LogSearchParams{Search: c.search, SearchType: c.searchType})
		if got := args[len(args)-1]; got != c.want {
			t.Errorf("search %q (type %q): pattern = %q, want %q", c.search, c.searchType, got, c.want)
		}
	}
}
