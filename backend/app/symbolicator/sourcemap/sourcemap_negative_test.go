package sourcemap

import "testing"

// "AADA": generated column 0, source 0, source line -1, source column 0.
// A negative source position must not wrap to a huge uint32 (which the TW
// builder then turns into line 0 by adding 1).
func TestParseNegativeSourceLine(t *testing.T) {
	m, err := Parse([]byte(`{"version":3,"sources":["a.js"],"names":[],"mappings":"AADA"}`))
	if err != nil {
		t.Fatalf("Parse: %v", err)
	}
	if len(m.Tokens) != 1 {
		t.Fatalf("got %d tokens, want 1", len(m.Tokens))
	}
	if m.Tokens[0].SrcID != NoID {
		t.Errorf("SrcID = %d, want NoID for a negative source line (token %+v)", m.Tokens[0].SrcID, m.Tokens[0])
	}
}

// "DAAA": generated column -1. The token has no valid position and must not
// be stored at column 4294967295.
func TestParseNegativeGeneratedColumn(t *testing.T) {
	m, err := Parse([]byte(`{"version":3,"sources":["a.js"],"names":[],"mappings":"DAAA"}`))
	if err != nil {
		t.Fatalf("Parse: %v", err)
	}
	for _, tok := range m.Tokens {
		if tok.GenCol > 1<<31 {
			t.Errorf("token stored at wrapped generated column %d", tok.GenCol)
		}
	}
	if len(m.Tokens) != 0 {
		t.Errorf("got %d tokens, want the invalid segment dropped", len(m.Tokens))
	}
}

func TestParseAfterNegativeGeneratedColumn(t *testing.T) {
	// DCCCC puts the generated column at -1. CAAAA brings it back to 0.
	// Only the generated column may carry over from the rejected segment.
	m, err := Parse([]byte(`{"version":3,"sources":["a.js","b.js"],"names":["a","b"],"mappings":"DCCCC,CAAAA"}`))
	if err != nil {
		t.Fatal(err)
	}
	want := Token{GenLine: 0, GenCol: 0, SrcID: 0, SrcLine: 0, SrcCol: 0, NameID: 0}
	if len(m.Tokens) != 1 || m.Tokens[0] != want {
		t.Fatalf("got %+v, want only %+v", m.Tokens, want)
	}
}

func TestLookupTWNegativeSourceColumn(t *testing.T) {
	// The invalid source column at generated column 2 must end the previous
	// mapping. The next segment still uses it as the base for its delta.
	tw, err := BuildTW([]byte(`{"version":3,"sources":["a.js","b.js"],"names":[],"mappings":"AAAA,ECCD,EAAE"}`), nil)
	if err != nil {
		t.Fatal(err)
	}
	if frame, ok := LookupTW(tw, 0, 3); ok {
		t.Fatalf("invalid source column resolved to %+v", frame)
	}
	if frame, ok := LookupTW(tw, 0, 4); !ok || frame.File != "b.js" || frame.Line != 2 || frame.Col != 2 {
		t.Fatalf("got %+v, ok=%v, want b.js:2:2", frame, ok)
	}
}
