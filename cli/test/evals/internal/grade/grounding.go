package grade

import (
	"encoding/json"
	"regexp"
	"sort"
	"strconv"
	"strings"

	"mvdan.cc/sh/v3/syntax"

	"github.com/tracewayapp/traceway/cli/test/evals/internal/answer"
	"github.com/tracewayapp/traceway/cli/test/evals/internal/ops"
	"github.com/tracewayapp/traceway/cli/test/evals/internal/record"
)

// Grounding checks that the evidence is real:
//   - every evidence.call_id names a call that exists and succeeded (a shell
//     call succeeded when one of its operations did, even if a later command
//     in it, such as jq, failed). A call that failed is evidence only when
//     the claim says the failure is the point: the API refused the query, the
//     new test reproduces the panic;
//   - every grounding key appears in the output of at least one cited call
//     (what the model saw, or the raw traceway output inside that call). A
//     call whose output was cut at the cap is evidence for the part the
//     model saw, and for nothing past the cut. A coding tool often saves a
//     traceway command's output to a file and reads it with jq in a later
//     call: citing that later call cites the saved output too (savedSources);
//   - every UUID, 32-hex trace id or 16-hex hash in the answer appears in
//     some tool output or the prompt: no invented ids.
func Grounding(in *Input) *Verdict {
	v := newVerdict("grounding", true)
	run := in.Run
	sub := run.Submission
	if sub == nil {
		v.fail("no submission to ground")
		return v
	}
	var cited []*record.Call
	visibleOnly := map[*record.Call]bool{}
	if ev, ok := sub["evidence"].([]any); ok {
		for i, e := range ev {
			m, _ := e.(map[string]any)
			id, _ := m["call_id"].(string)
			c := run.CallByID(strings.TrimSpace(id))
			switch {
			case c == nil:
				v.fail("evidence[%d] cites %q, which is not a call", i, id)
			case c.Rejected:
				v.fail("evidence[%d] cites %s, which was never executed", i, id)
			case (!anyOpOK(c) || (len(c.Ops) == 0 && !c.OK && !searchStillAnswered(c))) && claimsFailure(m["claim"]):
				v.note("evidence[%d] cites %s, which failed, as the claim says", i, id)
				visibleOnly[c] = true
				cited = append(cited, c)
			case !anyOpOK(c) || (len(c.Ops) == 0 && !c.OK && !searchStillAnswered(c)):
				v.fail("evidence[%d] cites %s, which failed", i, id)
			case c.Truncated:
				v.note("evidence[%d] cites %s, whose output was truncated; only the part the model saw counts", i, id)
				visibleOnly[c] = true
				cited = append(cited, c)
			default:
				cited = append(cited, c)
			}
		}
	} else if in.Case.Suite == "perf" || in.Case.Suite == "debug" {
		v.fail("the submission cites no evidence")
	}
	for _, key := range in.Case.Expect.Grounding {
		found := false
		for _, c := range cited {
			if visibleOnly[c] && strings.Contains(unescapeJSON(c.Output), key) || !visibleOnly[c] && (callContains(c, key) || savedContains(run, c, key)) {
				found = true
				break
			}
		}
		if !found {
			v.fail("no cited call's output contains %q", key)
		}
	}
	if invented := InventedIDs(run); len(invented) > 0 {
		v.fail("ids in the answer that no tool returned: %s", strings.Join(invented, ", "))
	}
	return v
}

// failureWords are how a claim says that the cited command failed and that
// the failure is what it shows.
var failureWords = regexp.MustCompile(`(?i)\b(fail(s|ed|ing|ure)?|errors?|errored|reject(s|ed)?|refus(es|ed|al)|denied|forbidden|4[0-9]{2}|5[0-9]{2}|not (allowed|supported|available|permitted)|unavailable|panic(s|ked)?|crash(es|ed)?|reproduc(e|es|ed|ing))\b`)

func claimsFailure(claim any) bool {
	s, _ := claim.(string)
	for _, m := range failureWords.FindAllStringIndex(s, -1) {
		before := strings.Fields(strings.ToLower(s[:m[0]]))
		if len(before) > 0 && negations[strings.Trim(before[len(before)-1], ",;:(")] {
			continue
		}
		return true
	}
	return false
}

// negations are words that, right before a failure word, say there was none:
// "no errors", "without failures".
var negations = map[string]bool{"no": true, "without": true, "zero": true, "0": true, "never": true}

// callContains looks for a grounding key in what the model saw and in the
// raw output of the call's successful operations. When a later command in the
// call failed, only what the model saw counts: the raw output may never have
// reached it. MCP results are JSON, which escapes &, < and > (\u0026, \u003c,
// \u003e), so those are compared unescaped.
func callContains(c *record.Call, key string) bool {
	if !anyOpOK(c) {
		return false
	}
	if strings.Contains(unescapeJSON(c.Output), key) {
		return true
	}
	if !c.OK {
		return false
	}
	for _, op := range c.Ops {
		if op.OK && strings.Contains(unescapeJSON(op.Output), key) {
			return true
		}
	}
	return false
}

// savedContains looks for a grounding key in the traceway output a cited call
// read from a file: `traceway ... > trace.json` in one call, `jq ... trace.json`
// in the cited one. It is the same evidence as `traceway ... | jq ...` in one
// call, where the raw output counts as well. As there, a cited call that
// failed is evidence only for what the model saw.
func savedContains(run *record.Run, cited *record.Call, key string) bool {
	if !cited.OK {
		return false
	}
	for _, src := range savedSources(run, cited) {
		for _, op := range src.Ops {
			if op.OK && strings.Contains(unescapeJSON(op.Output), key) {
				return true
			}
		}
	}
	return false
}

// savedSources returns the earlier calls whose output the cited shell call
// read from a file: for every file the cited command names, the last call
// before it that wrote that file with a redirect or tee.
func savedSources(run *record.Run, cited *record.Call) []*record.Call {
	if cited.Tool != "shell" {
		return nil
	}
	read, _ := shellFiles(shellCommand(cited))
	if len(read) == 0 {
		return nil
	}
	writer := map[string]*record.Call{}
	for _, c := range run.Calls {
		if c == cited {
			break
		}
		if c.Tool != "shell" || c.Rejected || len(c.Ops) == 0 {
			continue
		}
		_, written := shellFiles(shellCommand(c))
		for _, f := range written {
			writer[f] = c
		}
	}
	var out []*record.Call
	seen := map[*record.Call]bool{}
	for _, f := range read {
		if c := writer[f]; c != nil && !seen[c] {
			seen[c] = true
			out = append(out, c)
		}
	}
	return out
}

func shellCommand(c *record.Call) string {
	var in struct {
		Command string `json:"command"`
	}
	_ = json.Unmarshal(c.Args, &in)
	return in.Command
}

// shellFiles lists the words of a command line that could name a file it
// reads (every argument with a path separator or an extension), and the files
// it writes with > or >> or tee.
func shellFiles(command string) (read, written []string) {
	file, err := syntax.NewParser(syntax.Variant(syntax.LangBash)).Parse(strings.NewReader(command), "")
	if err != nil {
		return nil, nil
	}
	syntax.Walk(file, func(n syntax.Node) bool {
		switch t := n.(type) {
		case *syntax.Redirect:
			if t.Word == nil {
				return true
			}
			name := ops.WordText(t.Word)
			switch t.Op {
			case syntax.RdrOut, syntax.AppOut, syntax.RdrAll, syntax.AppAll, syntax.ClbOut:
				written = append(written, name)
			case syntax.RdrIn:
				read = append(read, name)
			}
			return false
		case *syntax.CallExpr:
			for i, w := range t.Args {
				name := ops.WordText(w)
				if i == 0 || strings.HasPrefix(name, "-") {
					continue
				}
				if ops.WordText(t.Args[0]) == "tee" {
					written = append(written, name)
				} else if strings.ContainsAny(name, "/.") {
					read = append(read, name)
				}
			}
		}
		return true
	})
	return read, written
}

// anyOpOK reports whether a call has no operations (a plain shell command)
// or at least one that succeeded. A traceway command that failed inside a
// pipeline does not make the call evidence just because jq exited 0.
func anyOpOK(c *record.Call) bool {
	if len(c.Ops) == 0 {
		return true
	}
	for _, op := range c.Ops {
		if op.OK {
			return true
		}
	}
	return false
}

// searchStillAnswered reports whether a shell call failed only because its
// last command was a search that still answered: grep or rg that matched
// nothing (exit 1, "no such code" is evidence too), or one that could not
// read one of its paths but printed matches from the others (exit 2 with
// file:line: lines).
func searchStillAnswered(c *record.Call) bool {
	if c.Tool != "shell" {
		return false
	}
	exit, ok := shellExit(c.Output)
	if !ok || (exit != 1 && exit != 2) {
		return false
	}
	var in struct {
		Command string `json:"command"`
	}
	if json.Unmarshal(c.Args, &in) != nil {
		return false
	}
	file, err := syntax.NewParser(syntax.Variant(syntax.LangBash)).Parse(strings.NewReader(in.Command), "")
	if err != nil || len(file.Stmts) == 0 {
		return false
	}
	cmd := file.Stmts[len(file.Stmts)-1].Cmd
	for {
		b, ok := cmd.(*syntax.BinaryCmd)
		if !ok || (b.Op != syntax.Pipe && b.Op != syntax.PipeAll) {
			break
		}
		cmd = b.Y.Cmd
	}
	call, ok := cmd.(*syntax.CallExpr)
	if !ok || len(call.Args) == 0 {
		return false
	}
	switch call.Args[0].Lit() {
	case "grep", "egrep", "fgrep", "rg":
		return exit == 1 || matchLineRe.MatchString(c.Output)
	}
	return false
}

// matchLineRe is a search result line: path:line:text.
var matchLineRe = regexp.MustCompile(`(?m)^[^\s:]+:\d+:`)

// shellExitRe finds a shell call's exit status in its recorded output: the
// harness's "[exit status N]" at the end, or Claude Code's "Exit code N" at
// the start.
var shellExitRe = regexp.MustCompile(`\[exit status (\d+)\]\s*$|^Exit code (\d+)`)

func shellExit(out string) (int, bool) {
	m := shellExitRe.FindStringSubmatch(strings.TrimSpace(out))
	if m == nil {
		return 0, false
	}
	n, err := strconv.Atoi(m[1] + m[2])
	return n, err == nil
}

var jsonEscapes = strings.NewReplacer(`\u0026`, "&", `\u003c`, "<", `\u003e`, ">", `\u0027`, "'")

func unescapeJSON(s string) string {
	if !strings.Contains(s, `\u00`) {
		return s
	}
	return jsonEscapes.Replace(s)
}

var idRe = regexp.MustCompile(`(?i)\b(?:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}|[0-9a-f]{32}|[0-9a-f]{16})\b`)

// InventedIDs lists ids in the submission (and final text) that appear in no
// tool output and not in the prompt. The submit calls are left out of the
// corpus: their arguments are the submission itself.
func InventedIDs(run *record.Run) []string {
	raw, _ := json.Marshal(run.Submission)
	text := string(raw) + "\n" + run.FinalText
	var corpus strings.Builder
	corpus.WriteString(strings.ToLower(run.Prompt))
	for _, c := range run.Calls {
		if answer.IsSubmit(c.Tool) {
			continue
		}
		corpus.WriteString(strings.ToLower(c.Output))
		corpus.WriteString(strings.ToLower(string(c.Args)))
		for _, op := range c.Ops {
			corpus.WriteString(strings.ToLower(op.Output))
		}
	}
	all := corpus.String()
	seen := map[string]bool{}
	var out []string
	for _, id := range idRe.FindAllString(text, -1) {
		l := strings.ToLower(id)
		if seen[l] || isAllDigits(l) {
			continue
		}
		seen[l] = true
		if !strings.Contains(all, l) && !strings.Contains(all, strings.ReplaceAll(l, "-", "")) {
			out = append(out, id)
		}
	}
	sort.Strings(out)
	return out
}

func isAllDigits(s string) bool {
	for _, c := range s {
		if c < '0' || c > '9' {
			return false
		}
	}
	return true
}
