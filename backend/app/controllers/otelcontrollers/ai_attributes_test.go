package otelcontrollers

import (
	"encoding/json"
	"testing"
	"time"

	"github.com/google/uuid"
	commonpb "go.opentelemetry.io/proto/otlp/common/v1"
	tracepb "go.opentelemetry.io/proto/otlp/trace/v1"
)

func TestOpenInferenceModelFields(t *testing.T) {
	attrs := []*commonpb.KeyValue{
		strKV("openinference.span.kind", "LLM"),
		strKV("llm.model_name", "legacy"), strKV("llm.request.model_name", "requested"), strKV("llm.response.model_name", "served"),
		strKV("llm.provider", "azure"), strKV("llm.system", "openai"), strKV("llm.finish_reason", "stop"),
		intKV("llm.token_count.prompt", 13), intKV("llm.token_count.completion", 7),
		intKV("llm.token_count.prompt_details.cache_read", 6), intKV("llm.token_count.completion_details.reasoning", 2),
		{Key: "llm.cost.prompt", Value: &commonpb.AnyValue{Value: &commonpb.AnyValue_DoubleValue{DoubleValue: 0.125}}},
		{Key: "llm.cost.completion", Value: &commonpb.AnyValue{Value: &commonpb.AnyValue_DoubleValue{DoubleValue: 0.25}}},
	}
	span := &tracepb.Span{Attributes: attrs}
	row := buildAiTrace(uuid.New(), testProjectId, span, indexAIAttributes(attrs), nil, time.Now(), time.Second, "", "")
	if row.Model != "requested" || row.ResponseModel != "served" || row.Provider != "azure" || row.FinishReason != "stop" ||
		row.InputTokens != 13 || row.OutputTokens != 7 || row.TotalTokens != 20 || row.CachedTokens != 6 || row.ReasoningTokens != 2 ||
		row.InputCost != 0.125 || row.OutputCost != 0.25 || row.TotalCost != 0.375 {
		t.Fatalf("OpenInference model fields: %+v", row)
	}
	if conv := extractConversation(indexAIAttributes(attrs), testProjectId, uuid.New()); conv != nil {
		t.Fatalf("usage-only span has conversation content: %+v", conv)
	}

	span.Attributes = append(attrs, strKV("gen_ai.request.model", "preferred"), intKV("gen_ai.usage.input_tokens", 0),
		intKV("gen_ai.usage.total_cost", 0), intKV("llm.token_count.total", 25))
	row = buildAiTrace(uuid.New(), testProjectId, span, indexAIAttributes(span.Attributes), nil, time.Now(), time.Second, "", "")
	if row.Model != "preferred" || row.InputTokens != 0 || row.OutputTokens != 7 || row.TotalTokens != 25 || row.TotalCost != 0 {
		t.Fatalf("dual-format precedence: %+v", row)
	}
}

func TestOpenInferenceMessageOrderAndFallbacks(t *testing.T) {
	attrs := []*commonpb.KeyValue{
		strKV("openinference.span.kind", "LLM"),
		strKV("llm.input_messages.10.message.role", "tool"),
		strKV("llm.input_messages.10.message.tool_call_id", "c4"),
		strKV("llm.input_messages.10.message.contents.0.message_content.text", "09:00"),
		strKV("llm.input_messages.2.message.role", "user"),
		strKV("llm.input_messages.2.message.contents.42.message_content.text", "Open?"),
		strKV("llm.input_messages.2.message.contents.3.message_content.image.image.url", "example.png"),
		strKV("llm.output_messages.999999999.message.role", "assistant"),
		strKV("llm.output_messages.999999999.message.tool_calls.4.tool_call.function.name", "second"),
		strKV("llm.output_messages.999999999.message.tool_calls.2.tool_call.function.name", "first"),
		strKV("llm.output_messages.999999999.message.tool_calls.2.tool_call.id", "c4"),
		strKV("llm.output_messages.999999999.message.tool_calls.2.tool_call.function.arguments", "{}"),
		strKV("input.value", "fallback prompt"), strKV("output.value", "fallback answer"),
		strKV("custom", "kept"),
	}
	a := indexAIAttributes(attrs)
	var input []struct {
		Role  string
		Parts []aiMessagePart
	}
	err := json.Unmarshal([]byte(a.conversationSide("input", "gen_ai.prompt")), &input)
	if err != nil || len(input) != 2 || input[0].Role != "user" || len(input[0].Parts) != 2 ||
		input[0].Parts[0].URI != "example.png" || input[0].Parts[1].Content != "Open?" ||
		len(input[1].Parts) != 1 || input[1].Parts[0].ID != "c4" || input[1].Parts[0].Response != "09:00" {
		t.Fatalf("ordered messages: %+v (%v)", input, err)
	}
	count, names := parseToolCallsFromOutput(a.conversationSide("output", "gen_ai.completion"))
	if count != 2 || len(names) != 2 || names[0] != "first" || names[1] != "second" {
		t.Fatalf("tool calls: %v %v", count, names)
	}
	extra := filterNonStandardAiAttrs(extractAttributes(attrs))
	if len(extra) != 2 || extra["custom"] != "kept" || extra["openinference.span.kind"] != "LLM" {
		t.Fatalf("duplicate content on AI row: %v", extra)
	}
	delete(a, "llm.output_messages.999999999.message.role")
	if got := a.conversationSide("output", "gen_ai.completion"); got != "fallback answer" {
		t.Fatalf("output.value fallback: %s", got)
	}
	a["gen_ai.output.messages"] = strKV("", "[]").Value
	if got := a.conversationSide("output", "gen_ai.completion"); got != "[]" {
		t.Fatalf("dual-format content: %s", got)
	}
}
