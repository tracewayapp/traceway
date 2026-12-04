// Package sreagent runs an eval case through traceway-sre-agent instead of
// the harness's own model loop: the agent starts a real coding tool (Codex or
// Claude Code) in a worktree of the case's repository, with the traceway CLI
// pinned to the case's project, and writes what the tool did and answered.
// This package turns that into the record.Run the graders read.
package sreagent

import (
	"encoding/json"
	"sort"

	"github.com/tracewayapp/traceway/cli/test/evals/internal/answer"
)

// AnswerSchema is the JSON Schema of a case's final answer, built from the
// submit tool of the same kind so both ways of running a case are graded on
// one shape. It differs in two ways:
//
//   - It is strict (every property required, optional ones nullable, no
//     extras), which Codex structured output demands.
//   - Evidence names the command that showed it instead of a call id: a
//     coding tool does not number its tool calls for the model. Resolve maps
//     the command back to a call.
func AnswerSchema(kind string) map[string]any {
	raw, _ := json.Marshal(answer.Schema(kind))
	var schema map[string]any
	_ = json.Unmarshal(raw, &schema)
	citeCommand(schema, "evidence", "The shell command you ran whose output shows this, copied exactly as you ran it. One command per item. Only commands you ran in this session count")
	citeCommand(schema, "ruled_out", "The shell command you ran whose output rules it out, copied exactly as you ran it")
	strict(schema)
	return schema
}

// citeCommand replaces call_id with command in the items of an array
// property, keeping whether it was required.
func citeCommand(schema map[string]any, prop, desc string) {
	props, _ := schema["properties"].(map[string]any)
	arr, _ := props[prop].(map[string]any)
	items, _ := arr["items"].(map[string]any)
	itemProps, _ := items["properties"].(map[string]any)
	if itemProps == nil {
		return
	}
	if _, ok := itemProps["call_id"]; !ok {
		return
	}
	delete(itemProps, "call_id")
	itemProps["command"] = map[string]any{"type": "string", "description": desc}
	req, _ := items["required"].([]any)
	for i, r := range req {
		if r == "call_id" {
			req[i] = "command"
		}
	}
}

// strict rewrites a schema for OpenAI structured output: every object lists
// all of its properties as required and takes no others, and a property that
// was optional accepts null instead.
func strict(node map[string]any) {
	delete(node, "minItems")
	if items, ok := node["items"].(map[string]any); ok {
		strict(items)
	}
	props, ok := node["properties"].(map[string]any)
	if !ok {
		return
	}
	required := map[string]bool{}
	if req, ok := node["required"].([]any); ok {
		for _, r := range req {
			if s, ok := r.(string); ok {
				required[s] = true
			}
		}
	}
	names := make([]string, 0, len(props))
	for name, p := range props {
		names = append(names, name)
		child, ok := p.(map[string]any)
		if !ok {
			continue
		}
		strict(child)
		if !required[name] {
			nullable(child)
		}
	}
	sort.Strings(names)
	all := make([]any, len(names))
	for i, n := range names {
		all[i] = n
	}
	node["required"] = all
	node["additionalProperties"] = false
}

func nullable(node map[string]any) {
	switch t := node["type"].(type) {
	case string:
		node["type"] = []any{t, "null"}
	case []any:
		for _, x := range t {
			if x == "null" {
				return
			}
		}
		node["type"] = append(t, "null")
	}
	if enum, ok := node["enum"].([]any); ok {
		node["enum"] = append(enum, nil)
	}
}

// dropNulls removes null members, so an optional field the model left null
// reads like one it left out.
func dropNulls(v any) any {
	switch t := v.(type) {
	case map[string]any:
		for k, x := range t {
			if x == nil {
				delete(t, k)
				continue
			}
			t[k] = dropNulls(x)
		}
	case []any:
		for i, x := range t {
			t[i] = dropNulls(x)
		}
	}
	return v
}
