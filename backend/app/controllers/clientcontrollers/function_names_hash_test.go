package clientcontrollers

import (
	"bytes"
	"context"
	"encoding/base64"
	"strings"
	"testing"

	"github.com/google/uuid"

	"github.com/tracewayapp/traceway/backend/v2/app/services"
	"github.com/tracewayapp/traceway/backend/v2/app/storage"
)

type memoryStorage struct {
	files map[string][]byte
	read  []string
}

func (m *memoryStorage) Write(_ context.Context, key string, data []byte) error {
	m.files[key] = data
	return nil
}

func (m *memoryStorage) Delete(_ context.Context, key string) error {
	delete(m.files, key)
	return nil
}

func (m *memoryStorage) Read(_ context.Context, key string) ([]byte, error) {
	m.read = append(m.read, key[strings.LastIndex(key, "/")+1:])
	data, ok := m.files[key]
	if !ok {
		return nil, storage.ErrNotFound
	}
	return data, nil
}

const cartBundle = `class Cart{total(n){return n.items.length}}`

const cartMap = `{"version":3,"sources":["src/cart.ts"],"names":["Cart","total"],"mappings":"AAAA,MAAMA,KAEJC,SACE"}`

// The index of cartBundle as goja's parser named it, before the scan replaced it.
const cartIndexByGoja = "VFdTTQEAAAAEAAAAAQAAAAIAAAAAAAAAAAAAAAAAAAABAAAAAQAAAAAAAAAAAAAAAAAAAAYAAAABAAAABwAAAAAAAAAAAAAAAAAAAAsAAAADAAAAAwAAAAAAAAABAAAAAAAAABQAAAAEAAAABQAAAAAAAAABAAAAAAAAAAsAAABzcmMvY2FydC50cwAAAAAEAAAACQAAAENhcnR0b3RhbA=="

func resolveCart(t *testing.T, files map[string][]byte) (string, *memoryStorage) {
	t.Helper()
	services.InitSourceMapCache(100, 64<<20)
	previous := storage.Store
	t.Cleanup(func() { storage.Store = previous })
	project := uuid.New()
	store := &memoryStorage{files: map[string][]byte{}}
	for name, data := range files {
		store.files[services.SourceMapStorageKey(project, name)] = data
	}
	storage.Store = store
	trace := "TypeError: n is undefined\nanonymous()\n    cart.js:1:12\nanonymous()\n    cart.js:1:21"
	return services.ResolveStackTrace(context.Background(), project, trace, nil), store
}

// An issue must keep its hash when its functions get other names, or none: a server with another
// parser, or an index that an older server wrote, would split it in two.
func TestFunctionNamesDoNotEnterTheIssueHash(t *testing.T) {
	index, err := base64.StdEncoding.DecodeString(cartIndexByGoja)
	if err != nil {
		t.Fatal(err)
	}
	sourceMap := []byte(cartMap)
	hashes := map[string]bool{}
	for _, tc := range []struct {
		name  string
		files map[string][]byte
		want  string
	}{
		{
			"scan",
			map[string][]byte{"cart.js.map": sourceMap, "cart.js": []byte(cartBundle)},
			"TypeError: n is undefined\nCart()\n    src/cart.ts:3:3\ntotal()\n    src/cart.ts:4:5",
		},
		{
			"index by goja",
			map[string][]byte{"cart.js.map": sourceMap, "cart.js": []byte(cartBundle), "cart.js.tw": index},
			"TypeError: n is undefined\ntotal()\n    src/cart.ts:3:3\ntotal()\n    src/cart.ts:4:5",
		},
		{
			"no names",
			map[string][]byte{"cart.js.map": sourceMap, "cart.js": []byte(cartBundle + "}")},
			"TypeError: n is undefined\nanonymous()\n    src/cart.ts:3:3\nanonymous()\n    src/cart.ts:4:5",
		},
	} {
		got, _ := resolveCart(t, tc.files)
		if got != tc.want {
			t.Errorf("%s: got\n%s\nwant\n%s", tc.name, got, tc.want)
		}
		hashes[ComputeExceptionHash(got, false)] = true
	}
	if len(hashes) != 1 {
		t.Errorf("one error has %d hashes: %v", len(hashes), hashes)
	}
}

func TestIndexWrittenByGojaIsReadAndNotRebuilt(t *testing.T) {
	index, err := base64.StdEncoding.DecodeString(cartIndexByGoja)
	if err != nil {
		t.Fatal(err)
	}
	got, store := resolveCart(t, map[string][]byte{
		"cart.js.map": []byte(cartMap), "cart.js": []byte(cartBundle), "cart.js.tw": index,
	})
	if !strings.Contains(got, "total()\n    src/cart.ts:3:3") {
		t.Errorf("the stored index was not used:\n%s", got)
	}
	if len(store.read) != 1 || store.read[0] != "cart.js.tw" {
		t.Errorf("read %v, want the index alone", store.read)
	}
	for key, data := range store.files {
		if strings.HasSuffix(key, ".tw") && !bytes.Equal(data, index) {
			t.Error("the stored index was rewritten")
		}
	}
}
