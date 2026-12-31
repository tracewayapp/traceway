//go:build oxc && cgo

package sourcemap

import (
	"bytes"
	"math/rand"
	"slices"
	"strings"
	"testing"

	"github.com/tracewayapp/traceway/backend/v2/app/symbolicator/sourcemap/scopes"
)

func parseWith(t *testing.T, parser string, bundle []byte) ([]scopes.Transition, error) {
	t.Helper()
	if err := scopes.SetParser(parser); err != nil {
		t.Fatal(err)
	}
	return scopes.Parse(bundle)
}

func TestScanAndOxcWriteTheSameIndex(t *testing.T) {
	original := scopes.ActiveParser()
	defer func() { _ = scopes.SetParser(original) }()

	for _, tc := range parityCases {
		if tc.minifiedPath == nil {
			continue
		}
		t.Run(tc.name, func(t *testing.T) {
			mapBytes := mustRead(t, fixture(t, tc.mapPath...))
			bundle := mustRead(t, fixture(t, tc.minifiedPath...))
			var blobs [][]byte
			for _, parser := range []string{"scan", "oxc"} {
				if err := scopes.SetParser(parser); err != nil {
					t.Fatal(err)
				}
				blob, err := BuildTW(mapBytes, bundle)
				if err != nil {
					t.Fatalf("BuildTW(%s): %v", parser, err)
				}
				blobs = append(blobs, blob)
			}
			if !bytes.Equal(blobs[0], blobs[1]) {
				t.Error("the indexes differ")
			}
		})
	}
}

func TestScanAndOxcAgreeOnRandomScripts(t *testing.T) {
	original := scopes.ActiveParser()
	defer func() { _ = scopes.SetParser(original) }()

	pieces := strings.Fields("( ) [ ] { } () {} ` ${ ; , : ? => = + ++ / . ?. ... a 1 'x' /r/ if for else return function class async await yield of as extends static get // /* */ é function(){} ()=>{} x=>x class{} {a(){}}")
	pieces = append(pieces, "\n", " ")
	closers := map[byte]byte{'(': ')', '[': ']', '{': '}'}
	r := rand.New(rand.NewSource(1))
	read := 0
	for range 50_000 {
		var script, open []byte
		for range 1 + r.Intn(30) {
			script = append(script, pieces[r.Intn(len(pieces))]...)
			if r.Intn(2) == 0 {
				script = append(script, ' ')
			}
		}
		for _, c := range script {
			if closer, ok := closers[c]; ok {
				open = append(open, closer)
			} else if n := len(open); n > 0 && open[n-1] == c {
				open = open[:n-1]
			}
		}
		slices.Reverse(open)
		script = append(script, open...)

		scan, scanErr := parseWith(t, "scan", script)
		oxc, oxcErr := parseWith(t, "oxc", script)
		if (scanErr == nil) != (oxcErr == nil) || !slices.Equal(scan, oxc) {
			t.Fatalf("%q\nscan %v %v\noxc  %v %v", script, scan, scanErr, oxc, oxcErr)
		}
		if scanErr == nil && len(scan) > 0 {
			read++
		}
	}
	if read < 1_000 {
		t.Errorf("only %d scripts with functions were read", read)
	}
}
