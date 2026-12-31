//! The functions of a compile unit and the addresses each of them covers.

use addr2line::gimli::{self, Abbreviation, AttributeValue, DwTag, EntriesRaw, UnitOffset};

use super::{Dwarf, Slice, Unit};

type Range = (u64, u64);

/// A function, inlined call or block with code, and where its subtree ends in the list of them.
pub struct Node {
    pub offset: UnitOffset,
    /// File, line and column of the call, when it was inlined.
    pub call: [i64; 3],
    function: bool,
    ranges: Vec<Range>,
    end: usize,
}

/// The code of a compile unit.
#[derive(Default)]
pub struct Code {
    /// Its functions, inlined calls and blocks in the order of the file.
    pub nodes: Vec<Node>,
    /// Its top-level functions by address, and the node of each.
    functions: Vec<(Range, usize)>,
    /// Every address where one of the functions begins or ends.
    pub bounds: Vec<u64>,
}

impl Code {
    /// Reads a unit up to the first damaged entry; None when it holds no functions.
    pub fn read(dwarf: &Dwarf, unit: &Unit) -> Option<Self> {
        let mut entries = unit.entries_raw(None).ok()?;
        let root = entries.read_abbreviation().ok()??;
        if root.tag() != gimli::DW_TAG_compile_unit || !root.has_children() {
            return None;
        }
        entries.skip_attributes(root.attributes()).ok()?;
        let mut code = Code::default();
        // Of each open entry, its node when an address can be looked up inside it.
        let mut open: Vec<Option<usize>> = vec![];
        while !entries.is_empty() {
            let offset = entries.next_offset();
            let Ok(entry) = entries.read_abbreviation() else {
                break;
            };
            let Some(entry) = entry else {
                match open.pop() {
                    None => break,
                    Some(Some(node)) => code.nodes[node].end = code.nodes.len(),
                    Some(None) => {}
                }
                continue;
            };
            let mut node = None;
            if has_code(entry.tag()) {
                let Ok(read) = Node::read(dwarf, unit, &mut entries, entry, offset) else {
                    break;
                };
                node = code.add(read, entry.tag(), &open);
            } else if entries.skip_attributes(entry.attributes()).is_err() {
                break;
            }
            if entry.has_children() {
                open.push(node);
            }
        }
        for node in open.into_iter().flatten() {
            code.nodes[node].end = code.nodes.len();
        }
        code.functions.sort_by_key(|((start, _), _)| *start);
        (!code.functions.is_empty()).then_some(code)
    }

    /// Keeps a node that belongs to a function, and says which one it became.
    fn add(&mut self, mut node: Node, tag: DwTag, open: &[Option<usize>]) -> Option<usize> {
        if node.function {
            let ends = node.ranges.iter().flat_map(|(start, end)| [*start, *end]);
            self.bounds.extend(ends);
        }
        let index = self.nodes.len();
        match open.last() {
            Some(Some(_)) => {}
            None if tag == gimli::DW_TAG_subprogram => {
                let ranges = node.ranges.iter().map(|range| (*range, index));
                self.functions.extend(ranges);
            }
            _ => return None,
        }
        node.end = index + 1;
        self.nodes.push(node);
        Some(index)
    }

    /// The functions around an address, the outermost first.
    pub fn around(&self, address: u64) -> Vec<&Node> {
        let mut found = vec![];
        let after = self
            .functions
            .partition_point(|((start, _), _)| *start <= address);
        let Some(((_, end), root)) = after.checked_sub(1).map(|last| self.functions[last]) else {
            return found;
        };
        if address >= end {
            return found;
        }
        let (mut at, mut end) = (root, root + 1);
        while at < end {
            let node = &self.nodes[at];
            if !node.covers(address) {
                at = node.end;
                continue;
            }
            if node.function {
                found.push(node);
            }
            (at, end) = (at + 1, node.end);
        }
        found
    }
}

fn has_code(tag: DwTag) -> bool {
    matches!(
        tag,
        gimli::DW_TAG_subprogram | gimli::DW_TAG_inlined_subroutine | gimli::DW_TAG_lexical_block
    )
}

impl Node {
    fn read<'a>(
        dwarf: &Dwarf<'a>,
        unit: &Unit<'a>,
        entries: &mut EntriesRaw<'_, '_, Slice<'a>>,
        entry: &Abbreviation,
        offset: UnitOffset,
    ) -> gimli::Result<Self> {
        let (mut low, mut high, mut listed) = (None, None, None);
        let mut call = [0; 3];
        for spec in entry.attributes() {
            let attr = entries.read_attribute(*spec)?;
            match attr.name() {
                gimli::DW_AT_low_pc => low = dwarf.attr_address(unit, attr.value())?,
                gimli::DW_AT_high_pc => high = Some(attr.value()),
                gimli::DW_AT_ranges => listed = Some(attr.value()),
                gimli::DW_AT_call_file => call[0] = constant(attr.raw_value()),
                gimli::DW_AT_call_line => call[1] = constant(attr.raw_value()),
                gimli::DW_AT_call_column => call[2] = constant(attr.raw_value()),
                _ => {}
            }
        }
        let mut ranges = vec![];
        if let (Some(low), Some(high)) = (low, high) {
            let high = match high.udata_value() {
                Some(size) => Some(low.wrapping_add(size)),
                None => dwarf.attr_address(unit, high).ok().flatten(),
            };
            ranges.extend(high.map(|high| (low, high)));
        }
        if let Some(listed) = listed {
            match list(dwarf, unit, listed) {
                Ok(found) => ranges.extend(found),
                // A function whose list is damaged is left out, not cut to the half that reads.
                Err(_) => ranges.clear(),
            }
        }
        ranges.retain(|(start, end)| end > start);
        Ok(Node {
            offset,
            call,
            function: entry.tag() != gimli::DW_TAG_lexical_block,
            ranges,
            end: 0,
        })
    }

    fn covers(&self, address: u64) -> bool {
        self.ranges
            .iter()
            .any(|(start, end)| (*start..*end).contains(&address))
    }
}

fn list<'a>(
    dwarf: &Dwarf<'a>,
    unit: &Unit<'a>,
    value: AttributeValue<Slice<'a>>,
) -> gimli::Result<Vec<Range>> {
    let mut found = vec![];
    if let Some(mut ranges) = dwarf.attr_ranges(unit, value)? {
        while let Some(range) = ranges.next()? {
            found.push((range.begin, range.end));
        }
    }
    Ok(found)
}

fn constant(value: AttributeValue<Slice>) -> i64 {
    let unsigned = value.udata_value().map(|n| n as i64);
    unsigned.or_else(|| value.sdata_value()).unwrap_or(0)
}
