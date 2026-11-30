package otelcontrollers

import (
	"encoding/json"
	"maps"
	"slices"
	"strconv"
	"strings"

	commonpb "go.opentelemetry.io/proto/otlp/common/v1"
)

type aiAttributes map[string]*commonpb.AnyValue

func indexAIAttributes(attrs []*commonpb.KeyValue) aiAttributes {
	values := make(aiAttributes, len(attrs))
	for _, kv := range attrs {
		values[kv.GetKey()] = kv.GetValue()
	}
	return values
}

func (a aiAttributes) text(keys ...string) string {
	for _, key := range keys {
		if s := a[key].GetStringValue(); s != "" {
			return s
		}
	}
	return ""
}

func (a aiAttributes) integer(keys ...string) (int64, bool) {
	for _, key := range keys {
		if v, ok := a[key].GetValue().(*commonpb.AnyValue_IntValue); ok {
			return v.IntValue, true
		}
	}
	return 0, false
}

func (a aiAttributes) cost(keys ...string) (float64, bool) {
	for _, key := range keys {
		switch v := a[key].GetValue().(type) {
		case *commonpb.AnyValue_DoubleValue:
			return v.DoubleValue, true
		case *commonpb.AnyValue_IntValue:
			return float64(v.IntValue), true
		}
	}
	return 0, false
}

func (a aiAttributes) conversationSide(side, legacyKey string) string {
	if s := a.text(legacyKey); s != "" {
		return s
	}
	if v := a["gen_ai."+side+".messages"]; v != nil {
		// SDKs export structured message arrays or a JSON string containing the array.
		if s := anyValueToString(v); s != "" {
			return s
		}
	}
	if s := a.text("trace."+side, "span."+side); s != "" {
		return s
	}
	if a.text("openinference.span.kind") == "LLM" {
		if s := a.openInferenceMessages("llm." + side + "_messages."); s != "" {
			return s
		}
		return a.text(side + ".value")
	}
	return ""
}

func isOpenInferenceContent(key string) bool {
	return key == "input.value" || key == "output.value" ||
		strings.HasPrefix(key, "llm.input_messages.") || strings.HasPrefix(key, "llm.output_messages.")
}

type aiMessagePart struct {
	Type      string `json:"type"`
	Content   string `json:"content,omitempty"`
	URI       string `json:"uri,omitempty"`
	Modality  string `json:"modality,omitempty"`
	ID        string `json:"id,omitempty"`
	Name      string `json:"name,omitempty"`
	Arguments string `json:"arguments,omitempty"`
	Response  any    `json:"response,omitempty"`
}

type indexedMessage struct {
	role, content, toolCallID string
	contents, calls           map[int]aiMessagePart
}

func indexedField(field string) (int, string, bool) {
	index, tail, found := strings.Cut(field, ".")
	n, err := strconv.Atoi(index)
	return n, tail, found && err == nil && n >= 0
}

func (m *indexedMessage) set(field, value string) {
	switch field {
	case "role":
		m.role = value
	case "content":
		m.content = value
	case "tool_call_id":
		m.toolCallID = value
	default:
		group, tail, _ := strings.Cut(field, ".")
		n, key, ok := indexedField(tail)
		if !ok {
			return
		}
		switch group {
		case "tool_calls":
			call := m.calls[n]
			call.Type = "tool_call"
			switch key {
			case "tool_call.function.name":
				call.Name = value
			case "tool_call.function.arguments":
				call.Arguments = value
			case "tool_call.id":
				call.ID = value
			default:
				return
			}
			if m.calls == nil {
				m.calls = make(map[int]aiMessagePart)
			}
			m.calls[n] = call
		case "contents":
			var part aiMessagePart
			switch key {
			case "message_content.text":
				part = aiMessagePart{Type: "text", Content: value}
			case "message_content.image.image.url":
				part = aiMessagePart{Type: "uri", Modality: "image", URI: value}
			default:
				return
			}
			if m.contents == nil {
				m.contents = make(map[int]aiMessagePart)
			}
			m.contents[n] = part
		}
	}
}

func (m *indexedMessage) parts() []aiMessagePart {
	var parts []aiMessagePart
	if m.content != "" && len(m.contents) == 0 {
		parts = append(parts, aiMessagePart{Type: "text", Content: m.content})
	}
	for _, i := range slices.Sorted(maps.Keys(m.contents)) {
		parts = append(parts, m.contents[i])
	}
	if m.role == "tool" && m.toolCallID != "" {
		var response any = m.content
		if len(m.contents) > 0 {
			response = parts
			if len(parts) == 1 && parts[0].Type == "text" {
				response = parts[0].Content
			}
		}
		parts = []aiMessagePart{{Type: "tool_call_response", ID: m.toolCallID, Response: response}}
	}
	for _, i := range slices.Sorted(maps.Keys(m.calls)) {
		parts = append(parts, m.calls[i])
	}
	return parts
}

func (a aiAttributes) openInferenceMessages(prefix string) string {
	// Indices come from the sender and can be sparse or very large.
	// Keep only the indices present, both for messages and their nested parts.
	indexed := map[int]*indexedMessage{}
	for key, v := range a {
		tail, ok := strings.CutPrefix(key, prefix)
		if !ok {
			continue
		}
		n, tail, ok := indexedField(tail)
		field, message := strings.CutPrefix(tail, "message.")
		if !ok || !message {
			continue
		}
		if indexed[n] == nil {
			indexed[n] = &indexedMessage{}
		}
		indexed[n].set(field, v.GetStringValue())
	}
	type message struct {
		Role  string          `json:"role"`
		Parts []aiMessagePart `json:"parts"`
	}
	var messages []message
	for _, n := range slices.Sorted(maps.Keys(indexed)) {
		m := indexed[n]
		if parts := m.parts(); len(parts) != 0 && m.role != "" {
			messages = append(messages, message{Role: m.role, Parts: parts})
		}
	}
	if len(messages) == 0 {
		return ""
	}
	b, _ := json.Marshal(messages)
	return string(b)
}
