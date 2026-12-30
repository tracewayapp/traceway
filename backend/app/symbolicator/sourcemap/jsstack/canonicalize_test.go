package jsstack

import (
	"strings"
	"testing"
)

func TestCanonicalizeChrome(t *testing.T) {
	input := strings.Join([]string{
		"TypeError: Cannot read properties of undefined (reading 'name')",
		"    at renderUser (https://app.example.com/assets/app.min.js:1:13337)",
		"    at https://app.example.com/assets/app.min.js:1:24601",
		"    at async loadPage (https://app.example.com/assets/app.min.js:2:99)",
		"    at new Widget (https://app.example.com/assets/vendor.min.js:1:42)",
		"    at Object.run [as start] (https://app.example.com/assets/app.min.js:1:7)",
		"    at Array.forEach (<anonymous>)",
	}, "\n")

	got, ok := Canonicalize(input)
	if !ok {
		t.Fatal("expected chrome trace to be detected")
	}
	want := strings.Join([]string{
		"TypeError: Cannot read properties of undefined (reading 'name')",
		"renderUser()",
		"    https://app.example.com/assets/app.min.js:1:13337",
		"    https://app.example.com/assets/app.min.js:1:24601",
		"loadPage()",
		"    https://app.example.com/assets/app.min.js:2:99",
		"Widget()",
		"    https://app.example.com/assets/vendor.min.js:1:42",
		"Object.run()",
		"    https://app.example.com/assets/app.min.js:1:7",
		"    Array.forEach [native code]",
	}, "\n")
	if got != want {
		t.Errorf("got:\n%s\nwant:\n%s", got, want)
	}
}

func TestCanonicalizeNodeAndBun(t *testing.T) {
	input := strings.Join([]string{
		"Error: connect ECONNREFUSED",
		"    at TCPConnectWrap.afterConnect [as oncomplete] (node:net:1300:16)",
		"    at Module._compile (node:internal/modules/cjs/loader:1234:14)",
		"    at /srv/app/dist/server.js:10:5",
	}, "\n")

	got, ok := Canonicalize(input)
	if !ok {
		t.Fatal("expected node trace to be detected")
	}
	want := strings.Join([]string{
		"Error: connect ECONNREFUSED",
		"TCPConnectWrap.afterConnect()",
		"    node:net:1300:16",
		"Module._compile()",
		"    node:internal/modules/cjs/loader:1234:14",
		"    /srv/app/dist/server.js:10:5",
	}, "\n")
	if got != want {
		t.Errorf("got:\n%s\nwant:\n%s", got, want)
	}
}

func TestCanonicalizeChromeEval(t *testing.T) {
	input := strings.Join([]string{
		"Error: boom",
		"    at eval (eval at run (https://x.test/app.min.js:1:100), <anonymous>:5:9)",
	}, "\n")

	got, ok := Canonicalize(input)
	if !ok {
		t.Fatal("expected eval trace to be detected")
	}
	want := "Error: boom\neval()\n    https://x.test/app.min.js:1:100"
	if got != want {
		t.Errorf("got:\n%s\nwant:\n%s", got, want)
	}
}

func TestCanonicalizeFirefox(t *testing.T) {
	input := strings.Join([]string{
		"TypeError: user is undefined",
		"renderUser@https://app.example.com/assets/app.min.js:1:13337",
		"@https://app.example.com/assets/app.min.js:1:24601",
		"outer@https://app.example.com/assets/app.min.js line 2 > eval:1:1",
	}, "\n")

	got, ok := Canonicalize(input)
	if !ok {
		t.Fatal("expected firefox trace to be detected")
	}
	want := strings.Join([]string{
		"TypeError: user is undefined",
		"renderUser()",
		"    https://app.example.com/assets/app.min.js:1:13337",
		"    https://app.example.com/assets/app.min.js:1:24601",
		"outer()",
		"    https://app.example.com/assets/app.min.js:2:1",
	}, "\n")
	if got != want {
		t.Errorf("got:\n%s\nwant:\n%s", got, want)
	}
}

func TestCanonicalizeFirefoxNestedEvalMarkers(t *testing.T) {
	input := strings.Join([]string{
		"Error: deep",
		"f@https://x.test/app.min.js line 3 > eval line 1 > eval:1:9",
	}, "\n")

	got, ok := Canonicalize(input)
	if !ok {
		t.Fatal("expected firefox eval trace to be detected")
	}
	want := strings.Join([]string{
		"Error: deep",
		"f()",
		"    https://x.test/app.min.js:3:1",
	}, "\n")
	if got != want {
		t.Errorf("got:\n%s\nwant:\n%s", got, want)
	}
}

func TestCanonicalizeSafari(t *testing.T) {
	input := strings.Join([]string{
		"renderUser@https://app.example.com/assets/app.min.js:1:13337",
		"global code@https://app.example.com/assets/app.min.js:1:24601",
		"promiseReactionJob@[native code]",
	}, "\n")

	got, ok := Canonicalize(input)
	if !ok {
		t.Fatal("expected safari trace to be detected")
	}
	want := strings.Join([]string{
		"renderUser()",
		"    https://app.example.com/assets/app.min.js:1:13337",
		"global code()",
		"    https://app.example.com/assets/app.min.js:1:24601",
		"    promiseReactionJob [native code]",
	}, "\n")
	if got != want {
		t.Errorf("got:\n%s\nwant:\n%s", got, want)
	}
}

func TestCanonicalizePassthrough(t *testing.T) {
	cases := map[string]string{
		"canonical": "Error: boom\nanonymous()\n    minified.js:1:11",
		"go":        "runtime error: invalid memory address\nmain.handler(0x0)\n\t/srv/app/main.go:42 +0x1b",
		"message":   "Script error.",
		"email":     "Error: mail user@example.com bounced",
		"empty":     "",
	}
	for name, input := range cases {
		got, ok := Canonicalize(input)
		if ok {
			t.Errorf("%s: expected no detection", name)
		}
		if got != input {
			t.Errorf("%s: trace must pass through unchanged, got %q", name, got)
		}
	}
}

func TestCanonicalizeFirefoxDropsSyntheticFrames(t *testing.T) {
	input := strings.Join([]string{
		"TypeError: x is undefined",
		"assertValid@https://x.test/app.min.js:1:730",
		"handleCheckout@https://x.test/app.min.js:1:1383",
		"handleEvent*@https://x.test/app.min.js:1:2067",
		"async*loadRate@https://x.test/app.min.js:1:2223",
	}, "\n")

	got, ok := Canonicalize(input)
	if !ok {
		t.Fatal("expected firefox trace to be detected")
	}
	want := strings.Join([]string{
		"TypeError: x is undefined",
		"assertValid()",
		"    https://x.test/app.min.js:1:730",
		"handleCheckout()",
		"    https://x.test/app.min.js:1:1383",
		"loadRate()",
		"    https://x.test/app.min.js:1:2223",
	}, "\n")
	if got != want {
		t.Errorf("got:\n%s\nwant:\n%s", got, want)
	}
}

func TestCanonicalizeAndParseFramesGeckoAtInURL(t *testing.T) {
	input := strings.Join([]string{
		"TypeError: boom",
		"render@https://cdn.jsdelivr.net/npm/@tanstack/react-query@5.0.0/build/modern/index.js:42:10",
		"@http://localhost:5173/@vite/client:10:5",
		"outer@https://cdn.example.com/@scope/app.js line 2 > eval:1:1",
		"a@b@https://cdn.example.com/@scope/pkg@1.0.0/index.js:7:3",
		"load@/srv/app/node_modules/@scope/pkg/index.js:12:4",
	}, "\n")

	got, ok := Canonicalize(input)
	if !ok {
		t.Fatal("expected gecko trace to be detected")
	}
	want := strings.Join([]string{
		"TypeError: boom",
		"render()",
		"    https://cdn.jsdelivr.net/npm/@tanstack/react-query@5.0.0/build/modern/index.js:42:10",
		"    http://localhost:5173/@vite/client:10:5",
		"outer()",
		"    https://cdn.example.com/@scope/app.js:2:1",
		"a@b()",
		"    https://cdn.example.com/@scope/pkg@1.0.0/index.js:7:3",
		"load()",
		"    /srv/app/node_modules/@scope/pkg/index.js:12:4",
	}, "\n")
	if got != want {
		t.Errorf("Canonicalize got:\n%s\nwant:\n%s", got, want)
	}

	frames := ParseFrames(input)
	wantFrames := []Frame{
		{Function: "render", URL: "https://cdn.jsdelivr.net/npm/@tanstack/react-query@5.0.0/build/modern/index.js", Line: 42, Col: 10},
		{Function: "", URL: "http://localhost:5173/@vite/client", Line: 10, Col: 5},
		{Function: "outer", URL: "https://cdn.example.com/@scope/app.js", Line: 2, Col: 1},
		{Function: "a@b", URL: "https://cdn.example.com/@scope/pkg@1.0.0/index.js", Line: 7, Col: 3},
		{Function: "load", URL: "/srv/app/node_modules/@scope/pkg/index.js", Line: 12, Col: 4},
	}
	if len(frames) != len(wantFrames) {
		t.Fatalf("ParseFrames returned %d frames, want %d: %+v", len(frames), len(wantFrames), frames)
	}
	for i := range wantFrames {
		if frames[i] != wantFrames[i] {
			t.Errorf("frame[%d] = %+v, want %+v", i, frames[i], wantFrames[i])
		}
	}
}

func TestCanonicalizeAndParseFramesGeckoAtInName(t *testing.T) {
	for _, tc := range []struct{ name, loc string }{
		{"a@b", "/srv/x.js"},
		{"load@", "/srv/x.js"},
		{"a@b", "blob:null/1234"},
		{"a@b", "blob:https://example.test/1234"},
		{"a@b", "data:text/javascript,foo()"},
		{"render@/foo", "https://cdn.test/@scope/mod@1/index.js"},
		{"@/store/save", "https://app.test/assets/state.js"},
		{"a@b", "moz-extension://abc/@scope/bundle.js"},
		{"a@b", "file:/tmp/foo.js"},
		{"render", "webpack:///src/@scope/mod.js"},
		{"a@b", "bundle.js"},
		{"a@b", "./lib/foo.js"},
		{"a@b", "src/@scope/bundle.js"},
		{"a@b", "@scope/mod.js"},
		{"load", "bundle.js?from=a@b.test"},
		{"load", "bundle.js#user@host"},
		{"load", "/assets/app.js?redirect=@https://cdn.test/other.js"},
		{"load", "/assets/app.js#redirect=@https://cdn.test/other.js"},
		{"a@b", "bundle.js?redirect=@https://cdn.test/other.js"},
		{"#save@/foo", "https://app.test/@scope/app.js?next=@https://cdn.test/other.js"},
		{"a@b#c", "https://app.test/app.js"},
		{"a@b?c", "https://app.test/app.js"},
		{"a@b#c", "/assets/app.js?redirect=@https://cdn.test/other.js"},
		{"a@b?c", "/assets/app.js"},
		{"a@b#c", "bundle.js"},
		{"render@http://route", "https://app.test/app.js"},
		{"render@http://route/get", "https://app.test/@scope/app.js?next=@https://cdn.test/other.js"},
		{"render", "https://app.test/proxy/@https://cdn.test/other.js"},
		{"render", "/proxy/@https://cdn.test/other.js"},
		{"render", "data:text/javascript,alert('@https://app.test')"},
	} {
		input := tc.name + "@" + tc.loc + ":1:2"
		want := tc.name + "()\n    " + tc.loc + ":1:2"
		if got, ok := Canonicalize(input); !ok || got != want {
			t.Errorf("Canonicalize(%q) = %q, %v, want %q, true", input, got, ok, want)
		}

		frames := ParseFrames(input)
		wantFrame := Frame{Function: tc.name, URL: tc.loc, Line: 1, Col: 2}
		if len(frames) != 1 || frames[0] != wantFrame {
			t.Errorf("ParseFrames(%q) = %+v, want [%+v]", input, frames, wantFrame)
		}
	}
}
