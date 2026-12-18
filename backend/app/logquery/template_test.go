package logquery

import (
	"testing"
	"time"
)

func TestTemplateTruncAndSubstrCountCharacters(t *testing.T) {
	for _, tc := range []struct{ tmpl, want string }{
		{`{{trunc 2 .v}}`, "hé"},
		{`{{trunc -2 .v}}`, "ño"},
		{`{{trunc 6 .v}}`, "héllño"},
		{`{{trunc -6 .v}}`, "héllño"},
		{`{{substr 0 2 .v}}`, "hé"},
		{`{{substr 1 5 .v}}`, "éllñ"},
		{`{{substr 4 -1 .v}}`, "ño"},
		{`{{substr -1 2 .v}}`, "hé"},
		{`{{substr 6 9 .v}}`, ""},
		{`{{substr 7 -1 .v}}`, ""},
		{`{{substr 3 2 .v}}`, ""},
	} {
		funcs := newTemplateFuncs()
		tmpl, err := funcs.parse(tc.tmpl)
		if err != nil {
			t.Fatal(err)
		}
		got, err := funcs.render(tmpl, "", time.Time{}, map[string]string{"v": "héllño"})
		if err != nil {
			t.Fatal(err)
		}
		if got != tc.want {
			t.Errorf("%s = %q, want %q", tc.tmpl, got, tc.want)
		}
	}
}
