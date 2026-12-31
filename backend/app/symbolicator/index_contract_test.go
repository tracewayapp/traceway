package symbolicator

import (
	"bufio"
	"crypto/sha256"
	"encoding/hex"
	"flag"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/tracewayapp/traceway/backend/v2/app/symbolicator/dart"
	"github.com/tracewayapp/traceway/backend/v2/app/symbolicator/ios"
	"github.com/tracewayapp/traceway/backend/v2/app/symbolicator/sourcemap"
)

var update = flag.Bool("update", false, "rewrite testdata/indexes.sha256")

const contract = "testdata/indexes.sha256"

var dsymBuilds = map[string]string{
	"sample.dsym": "2dd71042118432be8f92dd4e3d3fe24a",
	"shop.dsym":   "4c4c448055553144a101f12b7a1daa02",
}

func buildIndex(path string) ([]byte, error) {
	data, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	switch filepath.Ext(path) {
	case ".map":
		bundle, err := os.ReadFile(strings.TrimSuffix(path, ".map"))
		if err != nil && !os.IsNotExist(err) {
			return nil, err
		}
		return sourcemap.BuildTW(data, bundle)
	case ".dsym":
		return ios.BuildFlat(data, dsymBuilds[filepath.Base(path)], "")
	default:
		return dart.BuildFlat(data)
	}
}

// The Go and Rust servers share one bucket, so an index either of them wrote has
// to be the index the other would have written. backend-rust checks the same list
// (src/symbols/mod.rs, index_tests).
func TestIndexesMatchTheContract(t *testing.T) {
	raw, err := os.ReadFile(contract)
	if err != nil {
		t.Fatal(err)
	}
	var out strings.Builder
	lines := bufio.NewScanner(strings.NewReader(string(raw)))
	for lines.Scan() {
		want, path, ok := strings.Cut(lines.Text(), "  ")
		if !ok {
			t.Fatalf("bad line %q", lines.Text())
		}
		blob, err := buildIndex(filepath.FromSlash(path))
		if err != nil {
			t.Fatalf("%s: %v", path, err)
		}
		sum := sha256.Sum256(blob)
		got := hex.EncodeToString(sum[:])
		fmt.Fprintf(&out, "%s  %s\n", got, path)
		if got != want && !*update {
			t.Errorf("%s: index hash %s, want %s", path, got, want)
		}
	}
	if *update {
		if err := os.WriteFile(contract, []byte(out.String()), 0o644); err != nil {
			t.Fatal(err)
		}
	}
}
