package scopes

import (
	"encoding/json"
	"os"
	"strings"
	"testing"
)

// backend-rust reads the same list (src/symbols/scopes.rs), which keeps the two scans in step.
func TestScanFindsTheFunctions(t *testing.T) {
	data, err := os.ReadFile("testdata/scopes.json")
	if err != nil {
		t.Fatal(err)
	}
	var list [][2]json.RawMessage
	if err := json.Unmarshal(data, &list); err != nil {
		t.Fatal(err)
	}
	for _, row := range list {
		var src string
		var want [][3]uint32
		if err := json.Unmarshal(row[0], &src); err != nil {
			t.Fatal(err)
		}
		if err := json.Unmarshal(row[1], &want); err != nil {
			t.Fatal(err)
		}
		got, ok := scan([]byte(src))
		if ok != (want != nil) {
			t.Errorf("%q: read %v, want %v", src, ok, want != nil)
			continue
		}
		if !ok {
			continue
		}
		if len(got) != len(want) {
			t.Errorf("%q: got %v, want %v", src, got, want)
			continue
		}
		for i, w := range want {
			if got[i] != (rawScope{start: w[0], end: w[1], namePos: w[2]}) {
				t.Errorf("%q: scope %d is %v, want %v", src, i, got[i], w)
			}
		}
	}
}

func TestScanRefusesWhatNestsTooDeep(t *testing.T) {
	nested := func(n int) []byte {
		return []byte(strings.Repeat("(", n) + "1" + strings.Repeat(")", n))
	}
	if _, ok := scan(nested(maxDepth - 1)); !ok {
		t.Error("refused a script at the limit")
	}
	if _, ok := scan(nested(maxDepth)); ok {
		t.Error("read a script past the limit")
	}
	if _, ok := scan([]byte(strings.Repeat("x=>", maxDepth) + "1")); ok {
		t.Error("read arrow functions past the limit")
	}
}

func TestScanRefusesInvalidUTF8(t *testing.T) {
	if _, err := parseScan([]byte("function a(){}//\xff")); err == nil {
		t.Error("read invalid utf-8")
	}
}

func TestSettingsThatNameGojaStillWork(t *testing.T) {
	original := ActiveParser()
	defer func() { activeBundleParser = original }()
	if err := SetParser("goja"); err != nil {
		t.Fatal(err)
	}
	if ActiveParser() != "scan" {
		t.Errorf("active parser is %q", ActiveParser())
	}
	if err := SetParser("acorn"); err == nil {
		t.Error("took an unknown parser")
	}
}
