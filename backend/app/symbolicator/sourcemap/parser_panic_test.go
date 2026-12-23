package sourcemap

import "testing"

func TestBundleThatPanicsTheParserStillResolves(t *testing.T) {
	sourceMap := []byte(`{"version":3,"sources":["src/pay.ts"],"names":[],"mappings":"AAAA"}`)
	blob, err := BuildTW(sourceMap, []byte("`\\u{10FFFF}`;"))
	if err != nil {
		t.Fatal(err)
	}
	if frame, ok := LookupTW(blob, 0, 0); !ok || frame.File != "src/pay.ts" || frame.Line != 1 {
		t.Fatalf("got %+v, %v", frame, ok)
	}
}
