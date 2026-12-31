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

// Compilers write a unit without children for a file that holds no functions, and
// every unit after it has to stay readable.
func TestUnitWithoutChildrenDoesNotHideTheNextOne(t *testing.T) {
	abbrev := []byte{
		1, 0x11, 0, 0, 0,
		2, 0x11, 1, 0x10, 0x17, 0, 0,
		3, 0x2e, 0, 0x03, 0x08, 0x11, 0x01, 0x12, 0x06, 0, 0,
		0,
	}
	function := []byte{2, 0, 0, 0, 0, 3, 'b', 'u', 'y', 0}
	function = binary.LittleEndian.AppendUint64(function, 0x1000)
	function = binary.LittleEndian.AppendUint32(function, 16)
	info := append(dwarfUnit(1), dwarfUnit(append(function, 0)...)...)

	header := []byte{1, 1, 1, 0xfb, 14, 13, 0, 1, 1, 1, 1, 0, 0, 0, 1, 0, 0, 1, 0, 'a', '.', 'c', 0, 0, 0, 0, 0}
	program := binary.LittleEndian.AppendUint64([]byte{0, 9, 2}, 0x1000)
	program = append(program, 3, 6, 1, 2, 16, 0, 1, 1)
	body := binary.LittleEndian.AppendUint32([]byte{4, 0}, uint32(len(header)))
	body = append(append(body, header...), program...)
	line := append(binary.LittleEndian.AppendUint32(nil, uint32(len(body))), body...)

	data, err := dwarf.New(abbrev, nil, nil, info, line, nil, nil, nil)
	if err != nil {
		t.Fatal(err)
	}
	flat := flatten(data, nil, "")
	if len(flat.entries) != 1 || len(flat.fns) != 1 || flat.fns[0] != "buy" || flat.frames[0].line != 7 {
		t.Fatalf("got %+v", flat)
	}
}
