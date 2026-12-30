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
