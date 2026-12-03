package sreagent

import (
	"bytes"
	"encoding/json"
	"fmt"
	"strings"

	"github.com/tracewayapp/traceway/cli/test/evals/internal/record"
)

// ExtractAnswer finds the JSON object in a coding tool's final message, by
// the agent's rules (traceway-sre-agent, src/agent/mod.rs): the whole
// message, each fenced block from the last, then of every complete object
// starting at any "{", the one holding the most of the required keys (the
// longest on a tie), and none that holds none of them, so a fragment such as
// one evidence item never passes for the answer. Each try is repeated with
// raw line breaks and tabs inside strings escaped. A model that is told to
// answer with JSON, rather than held to a schema by its tool, wraps it in
// prose that may hold braces and fences of its own.
func ExtractAnswer(text string, required []string) map[string]any {
	text = strings.TrimSpace(text)
	if m := wholeObject(text); m != nil && hasAny(m, required) {
		return m
	}
	blocks := fencedBlocks(text)
	for i := len(blocks) - 1; i >= 0; i-- {
		if m := wholeObject(strings.TrimSpace(blocks[i])); m != nil && hasAny(m, required) {
			return m
		}
	}
	return bestObject([]string{text, escapeRawControls(text)}, required)
}

// RecoverAnswer reads the answer of a run the agent recorded as having none,
// when an earlier agent's extraction missed the JSON in its final message.
// It reports whether it found one.
func RecoverAnswer(run *record.Run, kind string) bool {
	if run.StopReason != record.StopNoSubmit || run.Submission != nil || run.FinalText == "" {
		return false
	}
	answer := ExtractAnswer(run.FinalText, requiredKeys(AnswerSchema(kind)))
	if answer == nil {
		return false
	}
	dropNulls(answer)
	run.Submission, run.SubmitTool, run.StopReason, run.StopDetail = answer, kind, record.StopSubmitted, ""
	return true
}

func wholeObject(text string) map[string]any {
	for _, t := range []string{text, escapeRawControls(text)} {
		var m map[string]any
		if json.Unmarshal([]byte(t), &m) == nil && m != nil {
			return m
		}
	}
	return nil
}

// fencedBlocks are the contents of every ``` fence, in order.
func fencedBlocks(text string) []string {
	var blocks []string
	rest := text
	for {
		open := strings.Index(rest, "```")
		if open < 0 {
			return blocks
		}
		after := rest[open+3:]
		lineEnd := strings.IndexByte(after, '\n')
		if lineEnd < 0 {
			return blocks
		}
		body := after[lineEnd+1:]
		closing := strings.Index(body, "```")
		if closing < 0 {
			return blocks
		}
		blocks = append(blocks, body[:closing])
		rest = body[closing+3:]
	}
}

// bestObject is, of the JSON objects that start at some "{" of any of the
// texts and decode completely, the one with the most required keys, then
// the longest. An object with none of them is not an answer.
func bestObject(texts []string, required []string) map[string]any {
	var best map[string]any
	bestKeys, bestLen := 0, -1
	for _, text := range texts {
		for i := 0; i < len(text); i++ {
			if text[i] != '{' {
				continue
			}
			dec := json.NewDecoder(strings.NewReader(text[i:]))
			var m map[string]any
			if dec.Decode(&m) != nil || m == nil {
				continue
			}
			keys := 0
			for _, k := range required {
				if _, ok := m[k]; ok {
					keys++
				}
			}
			n := int(dec.InputOffset())
			if keys > bestKeys || keys == bestKeys && keys > 0 && n > bestLen {
				best, bestKeys, bestLen = m, keys, n
			}
		}
	}
	return best
}

// hasAny reports whether an object holds one of the required keys; with
// none required, any object will do.
func hasAny(m map[string]any, required []string) bool {
	if len(required) == 0 {
		return true
	}
	for _, k := range required {
		if _, ok := m[k]; ok {
			return true
		}
	}
	return false
}

// requiredKeys are the top-level keys a schema requires.
func requiredKeys(schema map[string]any) []string {
	var keys []string
	switch req := schema["required"].(type) {
	case []string:
		keys = req
	case []any:
		for _, k := range req {
			if s, ok := k.(string); ok {
				keys = append(keys, s)
			}
		}
	}
	return keys
}

// escapeRawControls escapes control characters that sit raw inside JSON
// strings.
func escapeRawControls(text string) string {
	var b bytes.Buffer
	inString, escaped := false, false
	for _, c := range text {
		if inString {
			switch {
			case escaped:
				escaped = false
			case c == '\\':
				escaped = true
			case c == '"':
				inString = false
			case c < 0x20:
				switch c {
				case '\n':
					b.WriteString(`\n`)
				case '\r':
					b.WriteString(`\r`)
				case '\t':
					b.WriteString(`\t`)
				default:
					fmt.Fprintf(&b, `\u%04x`, c)
				}
				continue
			}
		} else if c == '"' {
			inString = true
		}
		b.WriteRune(c)
	}
	return b.String()
}
