package sreagent

import (
	"encoding/json"
	"slices"
	"strings"

	"github.com/tracewayapp/traceway/cli/test/evals/internal/ops"
	"github.com/tracewayapp/traceway/cli/test/evals/internal/record"
)

// A coding tool does not number its tool calls for the model, so in an agent
// run the answer cites evidence by the command that produced it. The graders
// work on call ids. resolveCitations finds the call each cited command names
// and writes its id into the item, where grounding looks for it.

// resolveCitations fills call_id on the evidence and ruled_out items of an
// answer. An item whose command matches no call keeps the command as its
// call_id, so the grounding failure quotes what the model claimed to have run.
func resolveCitations(answer map[string]any, calls []*record.Call) {
	ResolveCitations(answer, calls)
}

// ResolveCitations is resolveCitations for a saved run: regrade calls it so a
// change to the matching below reaches runs that were already made.
func ResolveCitations(answer map[string]any, calls []*record.Call) {
	for _, key := range []string{"evidence", "ruled_out"} {
		items, _ := answer[key].([]any)
		for _, it := range items {
			m, ok := it.(map[string]any)
			if !ok {
				continue
			}
			cmd, ok := m["command"].(string)
			if !ok || strings.TrimSpace(cmd) == "" {
				continue
			}
			if c := matchCitation(cmd, calls); c != nil {
				m["call_id"] = c.ID
			} else {
				m["call_id"] = clip(strings.TrimSpace(cmd), 120)
			}
		}
	}
}

func clip(s string, n int) string {
	if len(s) <= n {
		return s
	}
	return s[:n] + "…"
}

// matchCitation finds the call a cited command names. It tries, in order: the
// same command line; one holding the other (a pipeline cited without its jq,
// or with a `cd` in front); the same traceway invocation, whatever the
// output flags and quoting; one of the coding tool's own file tools, cited as
// the shell command that does the same; and, last, nearly the same words.
// Among equal matches a call that succeeded wins, then the earliest.
func matchCitation(cited string, calls []*record.Call) *record.Call {
	cited = normalize(unwrapShell(strings.Trim(strings.TrimSpace(cited), "`")))
	if cited == "" {
		return nil
	}
	type cand struct {
		c      *record.Call
		script string
	}
	var shell []cand
	for _, c := range calls {
		if c.Tool != "shell" || c.Rejected {
			continue
		}
		shell = append(shell, cand{c, normalize(commandOf(c))})
	}
	pick := func(match func(cand) bool) *record.Call {
		var first *record.Call
		for _, k := range shell {
			if !match(k) {
				continue
			}
			if k.c.OK {
				return k.c
			}
			if first == nil {
				first = k.c
			}
		}
		return first
	}
	if c := pick(func(k cand) bool { return k.script == cited }); c != nil {
		return c
	}
	if len(cited) >= 12 {
		if c := pick(func(k cand) bool {
			return containsWords(k.script, cited) || len(k.script) >= 12 && containsWords(cited, k.script)
		}); c != nil {
			return c
		}
	}
	if want := tracewayArgvs(cited); len(want) > 0 {
		keys := make([][]string, len(want))
		for i, argv := range want {
			keys[i] = argvKey(argv)
		}
		if c := pick(func(k cand) bool {
			for _, op := range k.c.Ops {
				if len(op.Argv) == 0 {
					continue
				}
				got := argvKey(op.Argv)
				if slices.ContainsFunc(keys, func(w []string) bool { return slices.Equal(w, got) }) {
					return true
				}
			}
			return false
		}); c != nil {
			return c
		}
	}
	if c := matchQuestion(cited, calls); c != nil {
		return c
	}
	if c := matchFileTool(cited, calls); c != nil {
		return c
	}
	var best *record.Call
	bestScore := 0.7
	for _, k := range shell {
		if s := jaccard(cited, k.script); s > bestScore || s == bestScore && best != nil && !best.OK && k.c.OK {
			best, bestScore = k.c, s
		}
	}
	return best
}

// matchQuestion finds the question a cited `ask-operator ...` names. A model
// citing the operator's answer tends to shorten its own long question, so the
// closest question wins, however far from the original wording.
// containsWords reports whether needle appears in hay starting and ending
// at word boundaries, so "show 42" is not found in "show 420".
func containsWords(hay, needle string) bool {
	boundary := func(b byte) bool { return strings.IndexByte(" \t|;&><()'\"`", b) >= 0 }
	for i := 0; ; {
		j := strings.Index(hay[i:], needle)
		if j < 0 {
			return false
		}
		start, end := i+j, i+j+len(needle)
		if (start == 0 || boundary(hay[start-1]) || boundary(needle[0])) &&
			(end == len(hay) || boundary(hay[end]) || boundary(needle[len(needle)-1])) {
			return true
		}
		i = start + 1
	}
}

func matchQuestion(cited string, calls []*record.Call) *record.Call {
	if words := strings.Fields(cited); len(words) == 0 || words[0] != "ask-operator" {
		return nil
	}
	var best *record.Call
	// A shortened question still shares most of its words; one about
	// something else does not.
	bestScore := 0.3
	for _, c := range calls {
		if c.Rejected || !slices.ContainsFunc(c.Ops, func(op record.OpRecord) bool { return op.Op.Op == ops.OpAskUser }) {
			continue
		}
		if s := jaccard(cited, normalize(commandOf(c))); s > bestScore {
			best, bestScore = c, s
		}
	}
	return best
}

// Claude Code reads and searches files with tools of its own (Read, Grep,
// Glob), which are not shell commands. Asked for the command behind a piece of
// evidence, a model writes the shell equivalent: `rg -n flags src` for a Grep
// of "flags", `cat src/app.ts` for a Read. matchFileTool finds that call: a
// search by its pattern, a read by its path.
var (
	searchCommands = []string{"rg", "grep", "ag", "Grep"}
	readCommands   = []string{"cat", "head", "tail", "sed", "nl", "less", "bat", "awk", "Read"}
	listCommands   = []string{"ls", "find", "fd", "rg", "Glob"}
)

func matchFileTool(cited string, calls []*record.Call) *record.Call {
	words := citedWords(cited)
	if len(words) < 2 {
		return nil
	}
	verb, rest := words[0], words[1:]
	if verb == "git" {
		if rest[0] != "grep" || len(rest) < 2 {
			return nil
		}
		verb, rest = "grep", rest[1:]
	}
	// A pattern is one of the words, or, when it has spaces of its own, a
	// run of them: a path that happens to hold the pattern is not a search
	// for it.
	names := func(pattern string) bool {
		if strings.ContainsAny(pattern, " \t") {
			return strings.Contains(strings.Join(rest, " "), normalize(pattern))
		}
		return slices.Contains(rest, pattern)
	}
	var first *record.Call
	for _, c := range calls {
		if c.Rejected {
			continue
		}
		var in struct {
			FilePath string `json:"file_path"`
			Pattern  string `json:"pattern"`
		}
		_ = json.Unmarshal(c.Args, &in)
		hit := false
		switch c.Tool {
		case "Grep":
			hit = in.Pattern != "" && slices.Contains(searchCommands, verb) && names(in.Pattern)
		case "Glob":
			hit = in.Pattern != "" && slices.Contains(listCommands, verb) && names(in.Pattern)
		case "Read":
			names := in.FilePath != "" && slices.ContainsFunc(rest, func(w string) bool { return samePath(in.FilePath, w) })
			// A search of one file the tool read whole: the read saw every
			// line the search would print ("" matches every line).
			hit = names && (slices.Contains(readCommands, verb) ||
				slices.Contains(searchCommands, verb) && readShows(c.Output, searchPattern(rest)))
		}
		if !hit {
			continue
		}
		if c.OK {
			return c
		}
		if first == nil {
			first = c
		}
	}
	return first
}

// searchPattern is the pattern of a cited search: its first word that is not
// a flag.
func searchPattern(args []string) string {
	for _, w := range args {
		if !strings.HasPrefix(w, "-") {
			return w
		}
	}
	return ""
}

// readShows reports whether a file the tool read holds a line the cited
// search pattern finds: the empty pattern, or one of its alternatives
// (a|b) as written.
func readShows(output, pattern string) bool {
	if pattern == "" {
		return true
	}
	for _, alt := range strings.Split(pattern, "|") {
		if alt = strings.ReplaceAll(alt, `\`, ""); alt != "" && strings.Contains(output, alt) {
			return true
		}
	}
	return false
}

// citedWords splits a cited command into words, without the quotes a shell
// would remove.
func citedWords(s string) []string {
	words := strings.Fields(s)
	for i, w := range words {
		words[i] = strings.Trim(w, "'\"`")
	}
	return words
}

// samePath reports whether a cited path names the file a tool read: the same
// path, or its end from a directory boundary (a path relative to the
// repository).
func samePath(full, cited string) bool {
	cited = strings.TrimPrefix(cited, "./")
	if !strings.ContainsAny(cited, "/.") || len(cited) < 3 {
		return false
	}
	return full == cited || strings.HasSuffix(full, "/"+cited)
}

func commandOf(c *record.Call) string {
	var in struct {
		Command string `json:"command"`
	}
	_ = json.Unmarshal(c.Args, &in)
	return in.Command
}

func normalize(s string) string { return strings.Join(strings.Fields(s), " ") }

// argvKey is a traceway argv without what does not change the question
// asked: the output format.
func argvKey(argv []string) []string {
	out := make([]string, 0, len(argv))
	for i := 0; i < len(argv); i++ {
		a := argv[i]
		switch {
		case a == "-o" || a == "--output":
			i++
			continue
		case strings.HasPrefix(a, "--output="):
			continue
		}
		out = append(out, a)
	}
	return out
}

func jaccard(a, b string) float64 {
	as, bs := map[string]bool{}, map[string]bool{}
	for _, w := range strings.Fields(a) {
		as[w] = true
	}
	for _, w := range strings.Fields(b) {
		bs[w] = true
	}
	if len(as) == 0 || len(bs) == 0 {
		return 0
	}
	both := 0
	for w := range as {
		if bs[w] {
			both++
		}
	}
	return float64(both) / float64(len(as)+len(bs)-both)
}
