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

func TestTemplateNumberFunctionArguments(t *testing.T) {
	data := map[string]string{"ms": "1234.5678", "drop": "-2.348", "n": "4"}
	for _, tc := range []struct{ tmpl, want string }{
		{`{{add 3 2 5}}`, "10"},
		{`{{add 3 2}}`, "5"},
		{`{{add .n}}`, "4"},
		{`{{add .n .missing 1}}`, "5"},
		{`{{mul 5 2 3}}`, "30"},
		{`{{mul 5 2}}`, "10"},
		{`{{max 1 2 3}}`, "3"},
		{`{{max 3 2}}`, "3"},
		{`{{min 3 2 1}}`, "1"},
		{`{{min 1 2}}`, "1"},
		{`{{addf 3.5 2 5}}`, "10.5"},
		{`{{addf 3.5 2}}`, "5.5"},
		{`{{subf 5.5 2 1.5}}`, "2"},
		{`{{subf 5.5 2}}`, "3.5"},
		{`{{mulf 5.5 2 2.5}}`, "27.5"},
		{`{{mulf 5.5 2}}`, "11"},
		{`{{divf 10 2 4}}`, "1.25"},
		{`{{divf 10 4}}`, "2.5"},
		{`{{maxf 1 2.5 3}}`, "3"},
		{`{{maxf 2.5 1}}`, "2.5"},
		{`{{minf 2.5 3 1.5}}`, "1.5"},
		{`{{minf 1 2.5}}`, "1"},
		{`{{round 123.555555 3}}`, "123.556"},
		{`{{round 123.88571428571 5 .2}}`, "123.88572"},
		{`{{round 1.52 1 0}}`, "1.6"},
		{`{{round 1.5 1 0}}`, "1.5"},
		{`{{round 5 0 0}}`, "5"},
		{`{{round 5 0 .missing}}`, "5"},
		{`{{round 0 2 0}}`, "0"},
		{`{{round .ms 2}}`, "1234.57"},
		{`{{round .ms 0}}`, "1235"},
		{`{{round .ms -2}}`, "1200"},
		{`{{round .ms (add 1 1)}}`, "1234.57"},
		{`{{round .ms 17}}`, "1234.5678"},
		{`{{round .ms 400}}`, "1234.5678"},
		{`{{round .ms -400}}`, "0"},
		{`{{round .missing 2}}`, "0"},
		{`{{round .missing 400}}`, "0"},
		{`{{round .drop 2}}`, "-2.35"},
		{`{{round .drop 1}}`, "-2.3"},
		{`{{round .ms}}`, "1235"},
		{`{{round 2.5}}`, "3"},
		{`{{round -2.5}}`, "-3"},
		{`{{round -2.3}}`, "-2"},
	} {
		funcs := newTemplateFuncs()
		tmpl, err := funcs.parse(tc.tmpl)
		if err != nil {
			t.Fatal(err)
		}
		got, err := funcs.render(tmpl, "", time.Time{}, data)
		if err != nil {
			t.Errorf("%s: %v", tc.tmpl, err)
			continue
		}
		if got != tc.want {
			t.Errorf("%s = %q, want %q", tc.tmpl, got, tc.want)
		}
	}
}

func TestTemplateIntegerOverflowInAnyArgument(t *testing.T) {
	for _, text := range []string{
		`{{add 9223372036854775807 1}}`,
		`{{add 1 9223372036854775806 1}}`,
		`{{mul 4611686018427387904 2}}`,
		`{{mul 2 4611686018427387904 1}}`,
		`{{sub -9223372036854775808 1}}`,
	} {
		funcs := newTemplateFuncs()
		tmpl, err := funcs.parse(text)
		if err != nil {
			t.Fatal(err)
		}
		if got, err := funcs.render(tmpl, "", time.Time{}, nil); err == nil || !strings.Contains(err.Error(), "integer overflow") {
			t.Errorf("%s = %q, %v, want an integer overflow error", text, got, err)
		}
	}
}
