package tracequery

import (
	"strings"
	"testing"
)

func TestParseAccepts(t *testing.T) {
	for _, query := range []string{
		`{}`,
		`{ }`,
		`{ .http.method = "GET" }`,
		`{ span.http.status_code >= 500 && resource.service.name = "api" }`,
		`{ resource.service.name =~ "api|web" || name != "health" }`,
		`{ status = error && kind = server }`,
		`{ duration > 1.5s && duration < 1h30m }`,
		`{ span:duration > 100ms && span:status = ok && trace:rootService = "api" }`,
		`{ event.exception.message =~ ".*timeout.*" }`,
		`{ event:name = "exception" && link:traceID != nil }`,
		`{ span."attribute with spaces" = 1 }`,
		`{ .foo = nil } && { .bar != nil }`,
		`{ name = "a" } > { name = "b" }`,
		`{ name = "a" } >> { name = "b" } !~ { name = "c" }`,
		`({ name = "a" } && { name = "b" }) || { name = "c" }`,
		`{ } | count() > 2`,
		`{ } | avg(duration) > 1s | { status = error }`,
		`{ } | by(resource.service.name) | count() > 1`,
		`{ } | select(span.http.url, resource.k8s.pod.name)`,
		`{ } | coalesce()`,
		`({ } | count() > 1) && { status = error }`,
		`{ .a + 1 > 2 * 3 && -.b < 4 ^ 2 }`,
		`{ !(.a = 1) }`,
		`{ } | rate()`,
		`{ status = error } | rate() by (resource.service.name, name)`,
		`{ } | quantile_over_time(duration, .5, .9, .99) by (resource.service.name)`,
		`{ } | histogram_over_time(duration)`,
		`{ } | avg_over_time(span.http.response.size) by (name) | topk(5)`,
		`{ } | count_over_time() with (sample=true)`,
		`{ } | compare({ status = error })`,
		`{ } | compare({ status = error }, 5, 1700000000000000000, 1700000060000000000)`,
		`{ nestedSetLeft > 1 && nestedSetParent = -1 }`,
		`{ .a = 1 } with(exemplars=false)`,
	} {
		if _, err := Parse(query); err != nil {
			t.Errorf("Parse(%q): %v", query, err)
		}
	}
}

func TestParseRejects(t *testing.T) {
	for query, want := range map[string]string{
		``:                                      "empty",
		`count() > 2`:                           "starts with a spanset filter",
		`{ .a = }`:                              "expected a value",
		`{ .a = 1`:                              `expected "}"`,
		`{ foo = 1 }`:                           "unknown identifier",
		`{ span:bogus = 1 }`:                    "unknown intrinsic",
		`{ .a =~ 1 }`:                           "string regular expression",
		`{ .a =~ "(" }`:                         "invalid regular expression",
		`{ } | quantile_over_time(duration)`:    "at least one quantile",
		`{ } | quantile_over_time(duration, 2)`: "between 0 and 1",
		`{ } | rate() | topk(0)`:                "positive whole number",
		`{ .a = "unterminated }`:                "unterminated",
		`{ .a = 1 } $`:                          "unexpected character",
		`{ parent.span.a = 1 }`:                 "not supported",
		`{ } | compare({ status = error }) | topk(2)`: "compare",
		`{ } | compare({ status = error }, 2000)`:     "1 and 1000",
	} {
		_, err := Parse(query)
		if err == nil || !strings.Contains(err.Error(), want) {
			t.Errorf("Parse(%q) = %v, want an error containing %q", query, err, want)
		}
	}
}

func TestParseLimitsLength(t *testing.T) {
	if _, err := Parse("{ .a = \"" + strings.Repeat("x", MaxQueryLength) + "\" }"); err == nil {
		t.Fatal("a query over MaxQueryLength parsed")
	}
}

func TestPrecedence(t *testing.T) {
	q, err := Parse(`{ .a = 1 || .b = 2 && .c = 3 }`)
	if err != nil {
		t.Fatal(err)
	}
	cond := q.Pipeline.stages[0].(*spansetStage).e.(*filterExpr).cond.(*binaryExpr)
	if cond.op != "&&" || cond.l.(*binaryExpr).op != "||" {
		t.Fatalf("&& and || must associate left to right: %#v", cond)
	}
	q, err = Parse(`{ name = "a" } || { name = "b" } > { name = "c" }`)
	if err != nil {
		t.Fatal(err)
	}
	op := q.Pipeline.stages[0].(*spansetStage).e.(*spansetOp)
	if op.op != "||" || op.r.(*spansetOp).op != ">" {
		t.Fatalf("a structural operator must bind tighter than ||: %#v", op)
	}
}

func TestPredicatePushdown(t *testing.T) {
	for query, want := range map[string]string{
		`{ resource.service.name = "api" && span.http.status_code = 500 }`: "and(service=api,attribute=500)",
		`{ name = "a" || status = error }`:                                 "or(name=a,status=2)",
		`{ name = "a" || .x = 1 }`:                                         "true",
		`{ duration > 1s }`:                                                "duration>1000000000",
		`{ name = "a" } > { status = error }`:                              "status=2",
		`{ name = "a" } && { }`:                                            "true",
		`{ name = "a" } !> { kind = client }`:                              "kind=3",
		`{ .x = "y" && span.session.id = "S" }`:                            "true",
		`{ !(name = "a") }`:                                                "true",
		`{ trace:id = "ABCDEF" }`:                                          "trace_id=abcdef",
	} {
		q, err := Parse(query)
		if err != nil {
			t.Fatal(err)
		}
		if got := describePredicate(q.predicate()); got != want {
			t.Errorf("%s: predicate %s, want %s", query, got, want)
		}
	}
}
