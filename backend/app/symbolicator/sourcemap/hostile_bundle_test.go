package sourcemap

import (
	"strings"
	"testing"

	"github.com/tracewayapp/traceway/backend/v2/app/symbolicator/sourcemap/scopes"
)

// Anyone with a source map token can upload these. Each once ended the process or panicked the
// parser; the map has to work without them.
func TestHostileBundleKeepsItsMap(t *testing.T) {
	nested := func(open, inner, end string, n int) string {
		return strings.Repeat(open, n) + inner + strings.Repeat(end, n)
	}
	sourceMap := []byte(`{"version":3,"sources":["src/pay.ts"],"names":[],"mappings":"AAAA"}`)
	original := scopes.ActiveParser()
	defer func() { _ = scopes.SetParser(original) }()

	for _, tc := range []struct {
		name   string
		bundle string
	}{
		{"unicode escape", "`\\u{10FFFF}`;"},
		{"parentheses", nested("(", "1", ")", 20_000)},
		{"many parentheses", nested("(", "1", ")", 3_000_000)},
		{"for without a head", strings.Repeat("{for}", 220_000)},
		{"try without a block", strings.Repeat("try;", 1_100_000)},
		{"brackets", nested("[", "1", "]", 1_000_000)},
		{"blocks", nested("{", "", "}", 1_000_000)},
		{"objects", "x=" + nested("{a:", "1", "}", 1_000_000)},
		{"templates", nested("`${", "1", "}`", 1_000_000)},
		{"functions", nested("function a(){", "", "}", 1_000_000)},
		{"classes", "x=" + nested("class extends ", "a", "{}", 1_000_000)},
		{"arrows", "x=" + strings.Repeat("a=>", 1_000_000) + "1"},
		{"arrows in parameters", "x=" + nested("(a=", "1", ")=>1", 1_000_000)},
		{"arrows that end together", strings.Repeat("x="+strings.Repeat("a=>", 5_000)+"1;", 10)},
		{"arrows without parameters", "x=>1" + strings.Repeat(",=>1", 1_000_000)},
		{"unary operators", "x=" + strings.Repeat("!", 1_000_000) + "1"},
		{"ternaries", "x=" + strings.Repeat("a?b:", 1_000_000) + "1"},
		{"assignments", strings.Repeat("a=", 1_000_000) + "1"},
		{"else if", strings.Repeat("if(a){}else ", 1_000_000) + ";"},
		{"new", "x=" + strings.Repeat("new ", 1_000_000) + "a"},
		{"unclosed", strings.Repeat("({[`${", 1_000_000)},
	} {
		for _, parser := range scopes.AvailableParsers() {
			t.Run(tc.name+"/"+parser, func(t *testing.T) {
				if err := scopes.SetParser(parser); err != nil {
					t.Fatal(err)
				}
				blob, err := BuildTW(sourceMap, []byte(tc.bundle))
				if err != nil {
					t.Fatal(err)
				}
				if frame, ok := LookupTW(blob, 0, 0); !ok || frame.File != "src/pay.ts" || frame.Line != 1 {
					t.Errorf("got %+v, %v", frame, ok)
				}
			})
		}
	}
}
