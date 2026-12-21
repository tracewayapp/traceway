package logquery

import (
	"errors"
	"fmt"
	"strings"
	"testing"
	"time"
)

func TestTemplateTruncAndSubstrCountCharacters(t *testing.T) {
	data := map[string]string{"v": "héllño", "msg": "a界🚀"}
	for _, tc := range []struct{ tmpl, want string }{
		{`{{trunc 0 .v}}`, ""},
		{`{{trunc 2 .v}}`, "hé"},
		{`{{trunc -2 .v}}`, "ño"},
		{`{{trunc 6 .v}}`, "héllño"},
		{`{{trunc -6 .v}}`, "héllño"},
		{`{{trunc -99 .v}}`, "héllño"},
		{`{{trunc -1 ""}}`, ""},
		{`{{trunc -2 "hello"}}`, "lo"},
		{`{{substr 1 4 "hello"}}`, "ell"},
		{`{{.msg | trunc -2}}`, "界🚀"},
		{`{{.msg | substr 1 3}}`, "界🚀"},
		{`{{substr 0 2 .v}}`, "hé"},
		{`{{substr 1 5 .v}}`, "éllñ"},
		{`{{substr 4 -1 .v}}`, "ño"},
		{`{{substr -1 2 .v}}`, "hé"},
		{`{{substr -1 -1 .v}}`, ""},
		{`{{substr 4 99 .v}}`, "ño"},
		{`{{substr 2 2 .v}}`, ""},
		{`{{substr 6 9 .v}}`, ""},
		{`{{substr 7 -1 .v}}`, ""},
		{`{{substr 3 2 .v}}`, ""},
	} {
		funcs := newTemplateFuncs()
		tmpl, err := funcs.parse(tc.tmpl)
		if err != nil {
			t.Fatal(err)
		}
		got, err := funcs.render(tmpl, "", time.Time{}, data)
		if err != nil {
			t.Fatal(err)
		}
		if got != tc.want {
			t.Errorf("%s = %q, want %q", tc.tmpl, got, tc.want)
		}
	}
}

func TestTemplateTruncAndSubstrRespectByteLimit(t *testing.T) {
	count := maxTemplateOutput/len("é") + 1
	line := strings.Repeat("é", count)
	for _, format := range []string{`{{__line__ | trunc -%d}}`, `{{__line__ | substr 0 %d}}`} {
		expr := fmt.Sprintf(format, count)
		funcs := newTemplateFuncs()
		tmpl, err := funcs.parse(expr)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := funcs.render(tmpl, line, time.Time{}, nil); !errors.Is(err, errTemplateTooLong) {
			t.Errorf("%s: expected output size error, got %v", expr, err)
		}
	}
}
