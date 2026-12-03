// Package answer defines the final answer of a case: the structured result a
// perf or debug case submits and the report a write or setup case finishes
// with. The graders read it, and the coding tool is given its schema.
package answer

import (
	"fmt"
	"strings"

	"github.com/tracewayapp/traceway/cli/test/evals/internal/checklist"
)

// The kinds of final answer, by suite. A run records which one it gave.
const (
	Perf   = "submit_perf_diagnosis"
	Debug  = "submit_debug_diagnosis"
	Finish = "finish"
)

// For is the kind of answer a suite's cases give.
func For(suite string) string {
	switch suite {
	case "perf":
		return Perf
	case "debug":
		return Debug
	}
	return Finish
}

// IsSubmit reports whether a tool name is a final-answer tool. Records of
// runs made with the earlier harness hold such calls.
func IsSubmit(name string) bool { return name == Perf || name == Debug || name == Finish }

// DebugCategories are the debug answer's category values.
var DebugCategories = []string{"null_reference", "missing_key", "type_or_contract_mismatch", "race_or_duplicate", "timeout", "config", "resource_exhaustion", "logic", "unknown"}

// Schema is the shape of a case's final answer: what a perf or debug case
// submits, and what a write or setup case reports when it finishes.
func Schema(kind string) map[string]any {
	switch kind {
	case Perf:
		var rows []string
		for _, r := range checklist.Rows() {
			rows = append(rows, fmt.Sprintf("%s (%s)", r.ID, r.Title))
		}
		ids := checklist.IDs()
		item := map[string]any{"type": "string", "enum": ids}
		ruled := map[string]any{"type": "string", "enum": ids}
		item["description"] = "The bottleneck checklist row that explains the latency, or none_found when the latency is within expectations, or insufficient_evidence when the telemetry cannot tell. Rows: " + strings.Join(rows, "; ")
		return obj(map[string]any{
			"checklist_item": item,
			"category":       strProp("database, application, network, caching, infrastructure, or none"),
			"locus": obj(map[string]any{
				"endpoint": strProp("Endpoint name, e.g. GET /api/orders"),
				"span":     strProp("The dominating span or query"),
				"service":  strProp("Service name"),
				"host":     strProp("Host or instance, when the cause is host-specific"),
			}),
			"onset":      map[string]any{"type": []string{"string", "null"}, "description": "RFC 3339 time the slowness started, or null"},
			"evidence":   evidenceSchema(),
			"ruled_out":  map[string]any{"type": "array", "items": obj(map[string]any{"checklist_item": ruled, "call_id": strProp("Call id"), "reason": strProp("Why it is ruled out")}, "checklist_item", "reason")},
			"fix":        strProp("The concrete fix"),
			"confidence": map[string]any{"type": "string", "enum": []string{"low", "medium", "high"}},
			"report":     strProp("Your report to the user, in Markdown"),
		}, "checklist_item", "locus", "evidence", "fix", "confidence", "report")
	case Debug:
		return obj(map[string]any{
			"issue_hash":    strProp("The exception group hash (16 hex) of the issue you diagnosed. Set it whenever the issue has one: it is in the task text, in the /issues/<hash> URL, or in the exceptions list and show output. Leave it empty only when there is no exception group."),
			"occurrence_id": strProp("The occurrence you anchored on, if any"),
			"category":      map[string]any{"type": "string", "enum": DebugCategories},
			"culprit": obj(map[string]any{
				"file":   strProp("Workspace-relative file"),
				"symbol": strProp("Function or method"),
				"line":   intProp("Line number of the faulty statement, in the file as you found it; a line in the edited file is accepted too"),
			}, "file"),
			"evidence":              evidenceSchema(),
			"fix_summary":           strProp("What you changed or propose to change"),
			"files_changed":         map[string]any{"type": "array", "items": map[string]any{"type": "string"}},
			"needs_instrumentation": map[string]any{"type": "boolean", "description": "True when the telemetry cannot explain the failure and you added instrumentation instead of a fix"},
			"confidence":            map[string]any{"type": "string", "enum": []string{"low", "medium", "high"}},
			"report":                strProp("Your report to the user, in Markdown"),
		}, "category", "culprit", "evidence", "fix_summary", "needs_instrumentation", "confidence", "report")
	default:
		return obj(map[string]any{
			"summary": strProp("Your report to the user, in Markdown"),
			"changes": map[string]any{"type": "array", "items": obj(map[string]any{
				"action":    strProp("What you changed, e.g. snooze alert rule"),
				"target":    strProp("The record, e.g. rule 12"),
				"new_value": strProp("The new state"),
				"undo":      strProp("How to undo it"),
			}, "action", "target")},
		}, "summary", "changes")
	}
}

func evidenceSchema() map[string]any {
	return map[string]any{"type": "array", "minItems": 1, "items": obj(map[string]any{
		"call_id": strProp("Id of the tool call, e.g. c04"),
		"claim":   strProp("What that call showed"),
	}, "call_id", "claim")}
}

func obj(props map[string]any, required ...string) map[string]any {
	m := map[string]any{"type": "object", "properties": props, "additionalProperties": false}
	if len(required) > 0 {
		m["required"] = required
	}
	return m
}

func strProp(desc string) map[string]any {
	return map[string]any{"type": "string", "description": desc}
}

func intProp(desc string) map[string]any {
	return map[string]any{"type": "integer", "description": desc}
}
