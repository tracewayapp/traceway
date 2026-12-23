package dart

import (
	"debug/dwarf"
	"encoding/binary"
	"testing"
)

func dwarfUnit(entries ...byte) []byte {
	head := []byte{4, 0, 0, 0, 0, 0, 8}
	unit := binary.LittleEndian.AppendUint32(nil, uint32(len(head)+len(entries)))
	return append(append(unit, head...), entries...)
}

// A subprogram whose abstract origin is itself, as a damaged or hostile file can hold.
func TestNameOfStopsOnACycle(t *testing.T) {
	abbrev := []byte{
		1, 0x11, 1, 0, 0,
		2, 0x2e, 0, 0x31, 0x13, 0, 0,
		0,
	}
	data, err := dwarf.New(abbrev, nil, nil, dwarfUnit(1, 2, 12, 0, 0, 0, 0), nil, nil, nil, nil)
	if err != nil {
		t.Fatal(err)
	}
	reader := data.Reader()
	reader.Seek(12)
	entry, err := reader.Next()
	if err != nil || entry == nil || entry.Tag != dwarf.TagSubprogram {
		t.Fatalf("got %v, %v", entry, err)
	}
	if name := nameOf(data, entry); name != "<unknown>" {
		t.Fatalf("got %q", name)
	}
}
