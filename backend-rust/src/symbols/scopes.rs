//! Where each function of a JavaScript bundle starts, ends and is named, which is what turns a
//! frame's position into the name of the function around it. Go reads this off a parse tree; the
//! scan here keeps its own stack instead of recursing, so no bundle can overflow a thread's.

/// A function, arrow function or class: its span and where its name is, in bytes.
#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord)]
pub struct Scope {
    pub start: u32,
    pub end: u32,
    pub name: u32,
}

/// Where the innermost function changes, and where the bundle names the new one.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Transition {
    pub line: u32,
    pub col: u32,
    pub name: Option<(u32, u32)>,
}

/// The transitions of a bundle in lines and UTF-16 columns, as a source map counts them.
pub fn transitions(src: &str) -> Vec<Transition> {
    let scopes = scan(src);
    let mut offsets: Vec<u32> = scopes
        .iter()
        .flat_map(|s| [s.start, s.end, s.name])
        .collect();
    offsets.sort_unstable();
    offsets.dedup();
    let mut places = Vec::with_capacity(offsets.len());
    let (mut line, mut col) = (0, 0);
    for (i, c) in src.char_indices() {
        if places.len() == offsets.len() {
            break;
        }
        if offsets[places.len()] as usize == i {
            places.push((line, col))
        }
        if c == '\n' {
            line += 1;
            col = 0
        } else {
            col += c.len_utf16() as u32
        }
    }
    places.resize(offsets.len(), (line, col));
    let place = |offset: u32| {
        offsets
            .binary_search(&offset)
            .map_or((line, col), |i| places[i])
    };
    let mut events = Vec::with_capacity(scopes.len() * 2);
    for (i, scope) in scopes.iter().enumerate() {
        let (start, end) = (place(scope.start), place(scope.end));
        if start < end {
            events.push((start, true, i));
            events.push((end, false, i));
        }
    }
    events.sort_by_key(|(at, start, _)| (*at, *start));
    let mut out: Vec<Transition> = vec![];
    let mut open: Vec<usize> = vec![];
    for (n, &(at, start, scope)) in events.iter().enumerate() {
        if start {
            open.push(scope)
        } else if let Some(i) = open.iter().rposition(|s| *s == scope) {
            open.remove(i);
        }
        if events.get(n + 1).is_some_and(|next| next.0 == at) {
            continue;
        }
        let name = open.last().map(|i| place(scopes[*i].name));
        if out.last().is_none_or(|last| last.name != name) {
            out.push(Transition {
                line: at.0,
                col: at.1,
                name,
            })
        }
    }
    out
}

#[derive(Clone, Copy, PartialEq)]
enum Tok {
    Start,
    Word,
    /// A word that wants an expression after it: `return`, `typeof`, `case`.
    Operator,
    /// `else`, `do`, `try`, `finally`, `export`: a statement follows.
    Clause,
    Default,
    /// `if`, `for`, `while`, `with`, `switch`, `catch`: a parenthesis follows.
    Control,
    Value,
    Arrow,
    Dot,
    Punct(u8),
    /// `)`, with what its `(` was.
    Close(Role),
    /// `}`, and whether a statement ended with it.
    Brace(bool),
    /// The `:` of a label or a `case`.
    Label,
}
#[derive(Clone, Copy, PartialEq)]
enum Role {
    Plain,
    Control,
    Params(usize, bool),
}
#[derive(Clone, Copy, PartialEq)]
enum Kind {
    Paren(Role, u32),
    Bracket,
    /// Statements: the scope that ends here, and whether a statement does.
    Block(Option<usize>, bool),
    Object,
    Class(usize, bool),
    Template,
}
struct Level {
    kind: Kind,
    ternary: u32,
    /// In an object or a class: still reading a member's name.
    key: bool,
    /// Expression bodies of arrow functions, with the ternaries open when each began.
    arrows: Vec<(usize, u32)>,
    classes: Vec<(usize, bool)>,
}
impl Level {
    fn new(kind: Kind) -> Self {
        Level {
            kind,
            ternary: 0,
            key: matches!(kind, Kind::Object | Kind::Class(..)),
            arrows: vec![],
            classes: vec![],
        }
    }
}

struct Scanner<'a> {
    src: &'a [u8],
    at: usize,
    out: Vec<Scope>,
    levels: Vec<Level>,
    prev: Tok,
    /// The previous token's start and end, and the start of what an arrow after it begins with.
    prev_start: u32,
    prev_end: u32,
    params: u32,
    /// An `async` that may belong to the token after it.
    async_at: Option<u32>,
    /// Whether that `async` began a statement.
    async_statement: bool,
    /// A `function` or `class` whose name or parameters have not come yet.
    function: Option<(usize, bool)>,
    class: Option<usize>,
}

/// Deeper than any parser follows; past it a bundle's functions stay unnamed.
const MAX_LEVELS: usize = 100_000;

fn word(c: u8) -> bool {
    c.is_ascii_alphanumeric() || matches!(c, b'_' | b'$' | b'\\' | b'#') || c >= 0x80
}

pub fn scan(src: &str) -> Vec<Scope> {
    let mut s = Scanner {
        src: src.as_bytes(),
        at: 0,
        out: vec![],
        levels: vec![Level::new(Kind::Block(None, true))],
        prev: Tok::Start,
        prev_start: 0,
        prev_end: 0,
        params: 0,
        async_at: None,
        async_statement: false,
        function: None,
        class: None,
    };
    if s.src.starts_with(b"#!") {
        s.line()
    }
    if s.run() { s.out } else { vec![] }
}

impl Scanner<'_> {
    fn peek(&self, n: usize) -> u8 {
        self.src.get(self.at + n).copied().unwrap_or(0)
    }
    fn line(&mut self) {
        while self.at < self.src.len() && !matches!(self.src[self.at], b'\n' | b'\r') {
            self.at += 1
        }
    }
    fn top(&mut self) -> &mut Level {
        self.levels.last_mut().expect("the program's own level")
    }
    /// Skips blanks and comments; whether a line ended among them.
    fn blank(&mut self) -> bool {
        let mut newline = false;
        loop {
            match self.peek(0) {
                b' ' | b'\t' | 0x0b | 0x0c => self.at += 1,
                b'\n' | b'\r' => {
                    newline = true;
                    self.at += 1
                }
                b'/' if self.peek(1) == b'/' => self.line(),
                b'/' if self.peek(1) == b'*' => {
                    let body = &self.src[self.at + 2..];
                    let end = memchr::memmem::find(body, b"*/").unwrap_or(body.len());
                    newline |= body[..end].contains(&b'\n');
                    self.at = (self.at + end + 4).min(self.src.len())
                }
                0xc2 if self.peek(1) == 0xa0 => self.at += 2,
                0xe2 if self.peek(1) == 0x80 && matches!(self.peek(2), 0xa8 | 0xa9) => {
                    newline = true;
                    self.at += 3
                }
                0xef if self.peek(1) == 0xbb && self.peek(2) == 0xbf => self.at += 3,
                _ => return newline,
            }
        }
    }
    fn open(&mut self, start: u32, name: u32) -> usize {
        self.out.push(Scope {
            start,
            end: self.src.len() as u32,
            name,
        });
        self.out.len() - 1
    }
    /// Ends the arrow functions of this level that began with at least `ternary` ternaries open.
    fn end_arrows(&mut self, ternary: u32) {
        let end = self.prev_end;
        while let Some(&(scope, opened)) = self.top().arrows.last()
            && opened >= ternary
        {
            self.out[scope].end = end;
            self.top().arrows.pop();
        }
    }
    fn ends_expression(&self) -> bool {
        matches!(
            self.prev,
            Tok::Word | Tok::Value | Tok::Close(_) | Tok::Brace(_) | Tok::Punct(b']' | b'+')
        )
    }
    /// Whether a statement may begin after the previous token.
    fn statement(&mut self, newline: bool) -> bool {
        matches!(self.top().kind, Kind::Block(..))
            && (matches!(
                self.prev,
                Tok::Start
                    | Tok::Clause
                    | Tok::Default
                    | Tok::Label
                    | Tok::Brace(_)
                    | Tok::Close(Role::Control)
                    | Tok::Punct(b'{' | b';')
            ) || newline && self.ends_expression())
    }
    fn regex_follows(&self) -> bool {
        match self.prev {
            Tok::Word | Tok::Value | Tok::Dot => false,
            Tok::Close(role) => role == Role::Control,
            Tok::Brace(statement) => statement,
            Tok::Punct(c) => !matches!(c, b']' | b'+'),
            _ => true,
        }
    }
    fn string(&mut self, quote: u8) {
        self.at += 1;
        while self.at < self.src.len() {
            match self.src[self.at] {
                b'\\' => self.at += 1,
                b'\n' => return,
                c if c == quote => {
                    self.at += 1;
                    return;
                }
                _ => {}
            }
            self.at += 1
        }
    }
    fn regex(&mut self) {
        self.at += 1;
        let mut class = false;
        while self.at < self.src.len() {
            match self.src[self.at] {
                b'\\' => self.at += 1,
                b'[' => class = true,
                b']' => class = false,
                b'/' if !class => {
                    self.at += 1;
                    break;
                }
                b'\n' => return,
                _ => {}
            }
            self.at += 1
        }
        while word(self.peek(0)) {
            self.at += 1
        }
    }
    /// The rest of a template literal; false when it stopped at a `${`.
    fn template(&mut self) -> bool {
        while self.at < self.src.len() {
            match self.src[self.at] {
                b'\\' => self.at += 1,
                b'`' => {
                    self.at += 1;
                    return true;
                }
                b'$' if self.peek(1) == b'{' => {
                    self.at += 2;
                    return false;
                }
                _ => {}
            }
            self.at += 1
        }
        true
    }
    fn number(&mut self) {
        let hex = self.peek(0) == b'0' && matches!(self.peek(1), b'x' | b'X');
        loop {
            let c = self.peek(0);
            self.at += 1;
            let exponent = !hex && matches!(c, b'e' | b'E') && matches!(self.peek(0), b'+' | b'-');
            if exponent {
                self.at += 1
            }
            if !self.peek(0).is_ascii_alphanumeric() && !matches!(self.peek(0), b'_' | b'.') {
                return;
            }
        }
    }

    /// False when the source nests too deep.
    fn run(&mut self) -> bool {
        loop {
            if self.levels.len() > MAX_LEVELS {
                return false;
            }
            let newline = self.blank();
            if self.at >= self.src.len() {
                break;
            }
            let start = self.at as u32;
            let c = self.src[self.at];
            if newline
                && matches!(self.top().kind, Kind::Block(..) | Kind::Class(..))
                && self.ends_expression()
                && self.breaks_line(c)
            {
                self.end_arrows(0);
                let level = self.top();
                level.ternary = 0;
                level.key = matches!(level.kind, Kind::Class(..));
            }
            let was_async = self.async_at.take().filter(|_| !newline);
            let next = self.token(c, start, newline, was_async);
            self.prev = next;
            self.prev_start = start;
            self.prev_end = self.at as u32;
        }
        while !self.levels.is_empty() {
            self.end_arrows(0);
            self.levels.pop();
        }
        true
    }
    /// Whether a line break before this token ends the statement it follows.
    fn breaks_line(&self, c: u8) -> bool {
        match c {
            b'"' | b'\'' | b'{' | b'}' | b'!' | b'~' | b'@' => self.peek(1) != b'=',
            b'+' | b'-' => self.peek(1) == c,
            b'*' => false,
            _ if word(c) => {
                let end = self.word_end();
                !matches!(&self.src[self.at..end], b"in" | b"instanceof")
            }
            _ => false,
        }
    }
    fn word_end(&self) -> usize {
        let rest = &self.src[self.at..];
        let mut n = 0;
        while n < rest.len() && word(rest[n]) {
            // Line separators, a no-break space and a byte order mark end a word.
            if matches!(
                &rest[n..],
                [0xc2, 0xa0, ..] | [0xe2, 0x80, 0xa8 | 0xa9, ..] | [0xef, 0xbb, 0xbf, ..]
            ) {
                break;
            }
            n += if rest[n..].starts_with(b"\\u{") {
                rest[n..]
                    .iter()
                    .position(|b| *b == b'}')
                    .map_or(1, |i| i + 1)
            } else {
                1
            }
        }
        self.at + n.max(1)
    }

    fn token(&mut self, c: u8, start: u32, newline: bool, was_async: Option<u32>) -> Tok {
        match c {
            b'"' | b'\'' => {
                self.string(c);
                Tok::Value
            }
            b'`' => {
                self.at += 1;
                if self.template() {
                    return Tok::Value;
                }
                self.levels.push(Level::new(Kind::Template));
                Tok::Punct(b'(')
            }
            b'0'..=b'9' => {
                self.number();
                Tok::Value
            }
            b'.' if self.peek(1).is_ascii_digit() => {
                self.number();
                Tok::Value
            }
            b'.' => {
                if self.src[self.at..].starts_with(b"...") {
                    self.at += 3;
                    if matches!(self.top().kind, Kind::Object) {
                        self.top().key = false
                    }
                    return Tok::Punct(b'.');
                }
                self.at += 1;
                Tok::Dot
            }
            b'/' if self.regex_follows() => {
                self.regex();
                Tok::Value
            }
            _ if word(c) => self.word(start, newline, was_async),
            _ => self.punct(c, start, newline, was_async),
        }
    }

    fn word(&mut self, start: u32, newline: bool, was_async: Option<u32>) -> Tok {
        let end = self.word_end();
        let text = &self.src[self.at..end];
        self.at = end;
        let renamed = self.prev == Tok::Word
            && self.src[self.prev_start as usize..self.prev_end as usize] == *b"as";
        if self.prev == Tok::Dot || self.top().key || renamed {
            if text == b"static" && self.top().key && self.prev != Tok::Dot {
                return Tok::Clause;
            }
            return Tok::Word;
        }
        if let Some((scope, _)) = self.function {
            self.out[scope].name = start;
            return Tok::Word;
        }
        if let Some(scope) = self.class.take()
            && text != b"extends"
        {
            self.out[scope].name = start;
            return Tok::Word;
        }
        self.params = start;
        match text {
            b"function" => {
                let begin = was_async.unwrap_or(start);
                let statement = match was_async {
                    Some(_) => self.async_statement,
                    None => self.statement(newline),
                };
                let scope = self.open(begin, begin);
                self.function = Some((scope, statement));
                Tok::Word
            }
            b"class" => {
                let statement = self.statement(newline);
                let scope = self.open(start, start);
                self.top().classes.push((scope, statement));
                self.class = Some(scope);
                Tok::Word
            }
            b"async" => {
                self.async_statement = self.statement(newline);
                self.async_at = Some(start);
                Tok::Word
            }
            b"return" | b"typeof" | b"instanceof" | b"in" | b"new" | b"delete" | b"void"
            | b"throw" | b"case" | b"yield" | b"extends" => Tok::Operator,
            b"await" if self.prev != Tok::Control => Tok::Operator,
            b"of" if matches!(self.top().kind, Kind::Paren(Role::Control, _)) => Tok::Operator,
            b"else" | b"do" | b"try" | b"finally" | b"export" => Tok::Clause,
            b"default" => Tok::Default,
            b"await" if self.prev == Tok::Control => Tok::Control,
            b"if" | b"for" | b"while" | b"with" | b"switch" | b"catch" => Tok::Control,
            _ => {
                if let Some(at) = was_async {
                    self.params = at
                }
                Tok::Word
            }
        }
    }

    fn punct(&mut self, c: u8, start: u32, newline: bool, was_async: Option<u32>) -> Tok {
        self.at += 1;
        let key = self.top().key;
        match c {
            b'(' => {
                let mut begin = start;
                let role = if let Some((scope, statement)) = self.function.take() {
                    Role::Params(scope, statement)
                } else if key {
                    self.top().key = false;
                    Role::Params(self.open(start, start), false)
                } else if self.prev == Tok::Control {
                    Role::Control
                } else {
                    begin = was_async.unwrap_or(start);
                    Role::Plain
                };
                self.levels.push(Level::new(Kind::Paren(role, begin)));
                Tok::Punct(b'(')
            }
            b'[' => {
                self.levels.push(Level::new(Kind::Bracket));
                Tok::Punct(b'(')
            }
            b'{' => {
                let kind = self.brace(newline);
                self.levels.push(Level::new(kind));
                Tok::Punct(if matches!(kind, Kind::Block(..)) {
                    b'{'
                } else {
                    b'('
                })
            }
            b')' | b']' | b'}' => self.close(),
            b',' => {
                self.end_arrows(0);
                let level = self.top();
                level.ternary = 0;
                level.key = level.kind == Kind::Object;
                Tok::Punct(b',')
            }
            b';' => {
                self.end_arrows(0);
                let level = self.top();
                level.ternary = 0;
                level.classes.clear();
                level.key = matches!(level.kind, Kind::Class(..));
                Tok::Punct(b';')
            }
            b'=' if self.peek(0) == b'>' => {
                self.at += 1;
                let begin = self.params;
                let scope = self.open(begin, begin);
                let level = self.top();
                level.arrows.push((scope, level.ternary));
                Tok::Arrow
            }
            b'=' => {
                self.top().key = false;
                Tok::Punct(b'=')
            }
            b'?' if self.peek(0) == b'.' && !self.peek(1).is_ascii_digit() => {
                self.at += 1;
                Tok::Dot
            }
            b'?' if self.peek(0) == b'?' => {
                self.at += 1;
                Tok::Punct(b'?')
            }
            b'?' => {
                self.top().ternary += 1;
                Tok::Punct(b'?')
            }
            b':' => {
                if key {
                    self.top().key = false;
                    return Tok::Punct(b':');
                }
                let open = self.top().ternary;
                self.end_arrows(open);
                if open > 0 {
                    self.top().ternary -= 1;
                    Tok::Punct(b':')
                } else {
                    Tok::Label
                }
            }
            b'+' | b'-' if self.peek(0) == c => {
                self.at += 1;
                // After an operand it is a postfix, which ends the expression.
                if self.ends_expression() && !newline {
                    Tok::Punct(b'+')
                } else {
                    Tok::Punct(b'-')
                }
            }
            _ => Tok::Punct(b'-'),
        }
    }

    /// What the `{` just read opens.
    fn brace(&mut self, newline: bool) -> Kind {
        match self.prev {
            Tok::Close(Role::Params(scope, statement)) => {
                return Kind::Block(Some(scope), statement);
            }
            Tok::Arrow => {
                let scope = self.top().arrows.pop().map(|(scope, _)| scope);
                return Kind::Block(scope, true);
            }
            _ => {}
        }
        if (self.class.take().is_some() || !self.top().classes.is_empty() && self.ends_expression())
            && let Some((scope, statement)) = self.top().classes.pop()
        {
            return Kind::Class(scope, statement);
        }
        match self.prev {
            Tok::Start
            | Tok::Clause
            | Tok::Control
            | Tok::Label
            | Tok::Brace(_)
            | Tok::Close(_)
            | Tok::Punct(b'{' | b';') => Kind::Block(None, true),
            Tok::Word | Tok::Value if newline => Kind::Block(None, true),
            _ => Kind::Object,
        }
    }

    /// The end of the innermost level.
    fn close(&mut self) -> Tok {
        self.end_arrows(0);
        if self.levels.len() == 1 {
            return Tok::Brace(true);
        }
        let end = self.at as u32;
        let kind = self.levels.pop().expect("a level was opened").kind;
        match kind {
            Kind::Paren(role, begin) => {
                self.params = begin;
                Tok::Close(role)
            }
            Kind::Bracket => Tok::Punct(b']'),
            Kind::Object => Tok::Brace(false),
            Kind::Template => {
                if self.template() {
                    Tok::Value
                } else {
                    self.levels.push(Level::new(Kind::Template));
                    Tok::Punct(b'(')
                }
            }
            Kind::Class(scope, statement) => {
                self.out[scope].end = end;
                Tok::Brace(statement)
            }
            Kind::Block(scope, statement) => {
                if let Some(scope) = scope {
                    self.out[scope].end = end
                }
                // A member's body leaves its class or object at the next member's name.
                let level = self.top();
                if matches!(level.kind, Kind::Class(..)) {
                    level.key =
                        level.arrows.is_empty() && level.key || scope.is_none() || !statement
                }
                Tok::Brace(statement)
            }
        }
    }
}
