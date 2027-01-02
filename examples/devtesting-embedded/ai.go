package main

import (
	"bytes"
	"cmp"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"hash/fnv"
	"html/template"
	"io"
	"net/http"
	"os"
	"strconv"
	"strings"
	"time"

	"github.com/gin-gonic/gin"
	"go.opentelemetry.io/otel/attribute"
	"go.opentelemetry.io/otel/codes"
	"go.opentelemetry.io/otel/trace"
)

const aiAPINetwork = "aiapi-network"

// The first configured provider wins. Select its credentials and model together
// so the chat page, the gateway request and the gen_ai span always agree.
var chatProviders = []struct {
	envPrefix, system, endpoint, defaultModel string
}{
	{"ORCAROUTER", "orcarouter", "https://api.orcarouter.ai/v1/chat/completions", "orcarouter/auto"},
	{"CHEAPER_INFERENCE", "cheaperinference", "https://api.cheaperinference.com/v1/chat/completions", "gpt-5.4-mini"},
	{"MARTLLM", "martllm", "https://api.martllm.com/v1/chat/completions", "deepseek/deepseek-v4-flash"},
	// UberLLM is MartLLM's old name; keep reading UBERLLM_API_KEY so existing .env files still work.
	{"UBERLLM", "martllm", "https://api.martllm.com/v1/chat/completions", "deepseek/deepseek-v4-flash"},
	{"WORLDROUTER", "worldrouter", "https://inference-api.worldrouter.ai/v1/chat/completions", "claude-sonnet-4-6:value-lite"},
	{"NODECODE", "nodecode", "https://api.nodecode.ai/v1/chat/completions", "nodecode-cyber-v1"},
	{"ATLARA", "atlara", "https://api.atlara.ai/v1/chat/completions", "DeepSeek-V4.1-Flash"},
	{"ATLASCLOUD", "atlascloud", "https://api.atlascloud.ai/v1/chat/completions", "deepseek-ai/deepseek-v4-flash"},
	{"AIGROW", "aigrow", "https://aigrow.gg/v1/chat/completions", "claude-haiku-5.5"},
	{"HOPSCOTCH", "hopscotch", "https://api.hopscotchlabs.ai/v1/chat/completions", "z-ai/glm-5.3"},
	{"OPENROUTER", "openrouter", "https://openrouter.ai/api/v1/chat/completions", "anthropic/claude-sonnet-5"},
	{"TRUSTEDROUTER", "trustedrouter", "https://api.trustedrouter.com/v1/chat/completions", "deepseek/deepseek-v4-flash"},
	{"AIAPI_NETWORK", aiAPINetwork, "https://api.aiapi.network/v1/chat/completions", "deepseek-v4.1-flash"},
	{"GMI", "gmicloud", "https://api.gmi-serving.com/v1/chat/completions", "deepseek-ai/DeepSeek-V4.1-Flash"},
	{"INFRON", "infron", "https://llm.onerouter.pro/v1/chat/completions", "qwen/qwen3.6-plus"},
}

type chatGateway struct {
	system, endpoint, apiKey, model string
}

func loadChatGateway() chatGateway {
	for _, provider := range chatProviders {
		if key := os.Getenv(provider.envPrefix + "_API_KEY"); key != "" {
			return chatGateway{
				system:   provider.system,
				endpoint: provider.endpoint,
				apiKey:   key,
				model:    cmp.Or(os.Getenv(provider.envPrefix+"_MODEL"), provider.defaultModel),
			}
		}
	}
	return chatGateway{}
}

func missingChatKeyMessage() string {
	var keys []string
	for _, provider := range chatProviders {
		keys = append(keys, provider.envPrefix+"_API_KEY")
	}
	return "To enable chat, set one provider key in examples/devtesting-embedded/.env (" + strings.Join(keys, ", ") + ")."
}

var aiHTTPClient = &http.Client{
	Timeout: 120 * time.Second,
	// A 307 or 308 can resend both the bearer token and the conversation.
	CheckRedirect: func(req *http.Request, via []*http.Request) error {
		origin := via[0].URL
		if req.URL.Scheme != origin.Scheme || req.URL.Host != origin.Host || len(via) >= 10 {
			return http.ErrUseLastResponse
		}
		return nil
	},
}

// --- Gateway wire types (OpenAI chat-completions compatible) ---

type orToolCall struct {
	Id       string `json:"id"`
	Type     string `json:"type"`
	Function struct {
		Name      string `json:"name"`
		Arguments string `json:"arguments"`
	} `json:"function"`
}

type orMessage struct {
	Role       string       `json:"role"`
	Content    *string      `json:"content,omitempty"`
	ToolCalls  []orToolCall `json:"tool_calls,omitempty"`
	ToolCallId string       `json:"tool_call_id,omitempty"`
}

func textMsg(role, content string) orMessage {
	return orMessage{Role: role, Content: &content}
}

type orTool struct {
	Type     string    `json:"type"`
	Function orToolDef `json:"function"`
}

type orToolDef struct {
	Name        string          `json:"name"`
	Description string          `json:"description"`
	Parameters  json.RawMessage `json:"parameters"`
}

type orRequest struct {
	Model     string      `json:"model"`
	Messages  []orMessage `json:"messages"`
	Tools     []orTool    `json:"tools,omitempty"`
	MaxTokens int         `json:"max_tokens,omitempty"`
	Usage     struct {
		Include bool `json:"include"`
	} `json:"usage"`
}

type orChoice struct {
	FinishReason string    `json:"finish_reason"`
	Message      orMessage `json:"message"`
}

type orResponse struct {
	Id      string          `json:"id"`
	Model   string          `json:"model"`
	Choices []orChoice      `json:"choices"`
	Cost    json.RawMessage `json:"cost"`
	Usage   struct {
		PromptTokens          int64           `json:"prompt_tokens"`
		CompletionTokens      int64           `json:"completion_tokens"`
		TotalTokens           int64           `json:"total_tokens"`
		Cost                  *float64        `json:"cost"`
		CostUSD               json.RawMessage `json:"cost_usd"`
		TotalCostMicrodollars *int64          `json:"total_cost_microdollars"`
	} `json:"usage"`
	Error *struct{} `json:"error"`
}

func (r *orResponse) totalCost(system string) (float64, bool) {
	// Infron reports the final cost outside usage. A missing amount is distinct from a zero charge.
	if system == "infron" {
		var cost *float64
		if err := json.Unmarshal(r.Cost, &cost); err != nil || cost == nil || *cost < 0 {
			return 0, false
		}
		return *cost, true
	}
	if micros := r.Usage.TotalCostMicrodollars; system == "trustedrouter" && micros != nil {
		return float64(*micros) / 1_000_000, true
	}
	cost := r.Usage.Cost
	// Other gateways may use cost_usd for an unrelated value of a different type.
	if system == aiAPINetwork && cost == nil && len(r.Usage.CostUSD) != 0 {
		if err := json.Unmarshal(r.Usage.CostUSD, &cost); err != nil {
			return 0, false
		}
	}
	if cost == nil || *cost < 0 {
		return 0, false
	}
	return *cost, *cost > 0 || system == aiAPINetwork
}

func mustSchema(v string) json.RawMessage { return json.RawMessage(v) }

// --- Agents ---

type agentDef struct {
	// TraceName becomes trace.name on the gen_ai spans, so each agent shows up
	// as its own entry on the AI Traces page while sharing the conversation.
	TraceName    string
	SystemPrompt string
	Tools        []orTool
	// MaxTurns bounds the tool-call loop per user message.
	MaxTurns int
}

var mainAgent = agentDef{
	TraceName: "Support Chat Agent",
	SystemPrompt: "You are a helpful support assistant for the Acme web shop. " +
		"Use the available tools whenever they can answer the question: weather, order lookups, server time. " +
		"Delegate research questions (documentation, product knowledge) to the research agent and " +
		"math/calculation questions to the math agent instead of answering from memory. " +
		"Keep answers short and conversational.",
	Tools: []orTool{
		{Type: "function", Function: orToolDef{
			Name:        "get_weather",
			Description: "Get the current weather for a city.",
			Parameters:  mustSchema(`{"type":"object","properties":{"city":{"type":"string","description":"City name"}},"required":["city"]}`),
		}},
		{Type: "function", Function: orToolDef{
			Name:        "lookup_order",
			Description: "Look up the status of a customer order by its order id.",
			Parameters:  mustSchema(`{"type":"object","properties":{"order_id":{"type":"string","description":"The order id, e.g. A-1042"}},"required":["order_id"]}`),
		}},
		{Type: "function", Function: orToolDef{
			Name:        "get_server_time",
			Description: "Get the current server date and time.",
			Parameters:  mustSchema(`{"type":"object","properties":{}}`),
		}},
		{Type: "function", Function: orToolDef{
			Name:        "ask_research_agent",
			Description: "Delegate a research or documentation question to the research sub-agent. It has access to the knowledge base.",
			Parameters:  mustSchema(`{"type":"object","properties":{"question":{"type":"string"}},"required":["question"]}`),
		}},
		{Type: "function", Function: orToolDef{
			Name:        "ask_math_agent",
			Description: "Delegate a math or calculation problem to the math sub-agent. It has a calculator.",
			Parameters:  mustSchema(`{"type":"object","properties":{"problem":{"type":"string"}},"required":["problem"]}`),
		}},
	},
	MaxTurns: 6,
}

var researchAgent = agentDef{
	TraceName: "Research Sub-Agent",
	SystemPrompt: "You are a research sub-agent. Answer the question using the search_knowledge_base tool, " +
		"then reply with a concise summary of what you found. Always search before answering.",
	Tools: []orTool{
		{Type: "function", Function: orToolDef{
			Name:        "search_knowledge_base",
			Description: "Search the internal knowledge base for documentation snippets.",
			Parameters:  mustSchema(`{"type":"object","properties":{"query":{"type":"string"}},"required":["query"]}`),
		}},
	},
	MaxTurns: 4,
}

var mathAgent = agentDef{
	TraceName: "Math Sub-Agent",
	SystemPrompt: "You are a math sub-agent. Use the calculate tool for any arithmetic instead of computing yourself, " +
		"then reply with just the result and one short sentence.",
	Tools: []orTool{
		{Type: "function", Function: orToolDef{
			Name:        "calculate",
			Description: "Evaluate an arithmetic expression with + - * / and parentheses, e.g. \"12*(3+4)\".",
			Parameters:  mustSchema(`{"type":"object","properties":{"expression":{"type":"string"}},"required":["expression"]}`),
		}},
	},
	MaxTurns: 4,
}

// --- Chat session context threaded through every LLM/tool call ---

type chatContext struct {
	svc            *otelService
	gateway        chatGateway
	conversationId string
	userId         string
	events         []toolEvent
}

type toolEvent struct {
	Agent  string `json:"agent"`
	Tool   string `json:"tool"`
	Args   string `json:"args"`
	Result string `json:"result"`
}

// callGateway makes one chat-completions call and emits the gen_ai.* span
// Traceway promotes to an ai_traces row.
func (cc *chatContext) callGateway(ctx context.Context, agent agentDef, messages []orMessage) (*orResponse, error) {
	gateway := cc.gateway
	reqBody := orRequest{Model: gateway.model, Messages: messages, Tools: agent.Tools}
	reqBody.Usage.Include = true
	if gateway.system == aiAPINetwork {
		// AI API uses the output limit to size its credit reservation.
		reqBody.MaxTokens = 2000
	}

	payload, err := json.Marshal(reqBody)
	if err != nil {
		return nil, err
	}

	spanCtx, span := cc.svc.tr.Start(ctx, "chat "+gateway.model, trace.WithSpanKind(trace.SpanKindClient))
	defer span.End()

	promptJSON, _ := json.Marshal(map[string]any{"messages": messages})
	span.SetAttributes(
		attribute.String("trace.name", agent.TraceName),
		attribute.String("gen_ai.conversation.id", cc.conversationId),
		attribute.String("user.id", cc.userId),
		attribute.String("gen_ai.operation.name", "chat"),
		attribute.String("gen_ai.system", gateway.system),
		attribute.String("gen_ai.request.model", gateway.model),
		attribute.String("gen_ai.prompt", string(promptJSON)),
	)

	httpReq, err := http.NewRequestWithContext(spanCtx, http.MethodPost, gateway.endpoint, bytes.NewReader(payload))
	if err != nil {
		span.SetStatus(codes.Error, err.Error())
		return nil, err
	}
	httpReq.Header.Set("Content-Type", "application/json")
	httpReq.Header.Set("Authorization", "Bearer "+gateway.apiKey)
	// X-Title is optional app attribution. Keep it for the existing gateways.
	if gateway.system != "trustedrouter" && gateway.system != aiAPINetwork {
		httpReq.Header.Set("X-Title", "traceway devtesting-embedded")
	}

	// Error bodies and malformed redirect URLs can echo credentials. Errors
	// reach unauthenticated callers and, for sub-agents, the next prompt.
	fail := func(reason string) (*orResponse, error) {
		err := fmt.Errorf("%s: %s", gateway.system, reason)
		span.SetStatus(codes.Error, err.Error())
		return nil, err
	}

	httpResp, err := aiHTTPClient.Do(httpReq)
	if errors.Is(err, context.DeadlineExceeded) {
		return fail("request timed out")
	}
	if err != nil {
		return fail("request failed")
	}
	defer httpResp.Body.Close()
	if status := httpResp.StatusCode; status < 200 || status >= 300 {
		return fail(fmt.Sprintf("HTTP %d %s", status, http.StatusText(status)))
	}

	body, err := io.ReadAll(httpResp.Body)
	if err != nil {
		return fail("could not read response")
	}
	var resp orResponse
	if err := json.Unmarshal(body, &resp); err != nil {
		return fail("invalid chat response")
	}
	if resp.Error != nil || len(resp.Choices) == 0 {
		return fail("no chat completion returned")
	}

	completionJSON, _ := json.Marshal(map[string]any{"choices": resp.Choices})
	span.SetAttributes(
		attribute.String("gen_ai.response.model", resp.Model),
		attribute.Int64("gen_ai.usage.input_tokens", resp.Usage.PromptTokens),
		attribute.Int64("gen_ai.usage.output_tokens", resp.Usage.CompletionTokens),
		attribute.Int64("gen_ai.usage.total_tokens", resp.Usage.TotalTokens),
		attribute.String("gen_ai.response.finish_reason", resp.Choices[0].FinishReason),
		attribute.String("gen_ai.completion", string(completionJSON)),
	)
	if cost, ok := resp.totalCost(gateway.system); ok {
		span.SetAttributes(attribute.Float64("gen_ai.usage.total_cost", cost))
	}

	return &resp, nil
}

// runAgent drives one agent's tool-call loop and returns its final text reply.
func (cc *chatContext) runAgent(ctx context.Context, agent agentDef, userContent string, history []orMessage) (string, error) {
	messages := []orMessage{textMsg("system", agent.SystemPrompt)}
	messages = append(messages, history...)
	messages = append(messages, textMsg("user", userContent))

	for turn := 0; turn < agent.MaxTurns; turn++ {
		resp, err := cc.callGateway(ctx, agent, messages)
		if err != nil {
			return "", err
		}

		msg := resp.Choices[0].Message
		if len(msg.ToolCalls) == 0 {
			if msg.Content != nil {
				return *msg.Content, nil
			}
			return "", nil
		}

		messages = append(messages, msg)
		for _, call := range msg.ToolCalls {
			result := cc.executeTool(ctx, agent, call.Function.Name, call.Function.Arguments)
			messages = append(messages, orMessage{
				Role:       "tool",
				Content:    &result,
				ToolCallId: call.Id,
			})
		}
	}
	return "I hit my tool-call limit before finishing. Please try a simpler question.", nil
}

// executeTool runs a fake tool (or a sub-agent) inside a plain child span.
// Tool spans deliberately carry no gen_ai.* attributes: the tool calls are
// already captured on the LLM rows via the completion payload, and gen_ai
// attributes here would promote each execution to its own ai_traces row.
func (cc *chatContext) executeTool(ctx context.Context, agent agentDef, name, args string) string {
	toolCtx, span := cc.svc.tr.Start(ctx, "tool "+name, trace.WithAttributes(
		attribute.String("tool.name", name),
		attribute.String("tool.agent", agent.TraceName),
		attribute.String("tool.args", truncate(args, 500)),
	))
	defer span.End()

	result := cc.dispatchTool(toolCtx, name, args)
	span.SetAttributes(attribute.String("tool.result", truncate(result, 500)))

	cc.events = append(cc.events, toolEvent{
		Agent:  agent.TraceName,
		Tool:   name,
		Args:   truncate(args, 300),
		Result: truncate(result, 300),
	})
	return result
}

func (cc *chatContext) dispatchTool(ctx context.Context, name, args string) string {
	var params map[string]string
	if err := json.Unmarshal([]byte(args), &params); err != nil {
		params = map[string]string{}
	}

	switch name {
	case "get_weather":
		return fakeWeather(params["city"])
	case "lookup_order":
		return fakeOrderStatus(params["order_id"])
	case "get_server_time":
		return time.Now().Format("Monday, 2 Jan 2006 15:04:05 MST")
	case "search_knowledge_base":
		return fakeKnowledgeBase(params["query"])
	case "calculate":
		value, err := evalArithmetic(params["expression"])
		if err != nil {
			return "error: " + err.Error()
		}
		return strconv.FormatFloat(value, 'f', -1, 64)
	case "ask_research_agent":
		reply, err := cc.runAgent(ctx, researchAgent, params["question"], nil)
		if err != nil {
			return "research agent failed: " + err.Error()
		}
		return reply
	case "ask_math_agent":
		reply, err := cc.runAgent(ctx, mathAgent, params["problem"], nil)
		if err != nil {
			return "math agent failed: " + err.Error()
		}
		return reply
	default:
		return "unknown tool: " + name
	}
}

// --- Fake tool implementations (deterministic per input, no external calls) ---

func pick(seed string, options []string) string {
	h := fnv.New32a()
	h.Write([]byte(seed))
	return options[int(h.Sum32())%len(options)]
}

func fakeWeather(city string) string {
	if city == "" {
		return "error: city is required"
	}
	condition := pick(city, []string{"sunny", "partly cloudy", "overcast", "light rain", "thunderstorms", "windy"})
	h := fnv.New32a()
	h.Write([]byte(city + "-temp"))
	temp := 8 + int(h.Sum32())%22
	return fmt.Sprintf("Weather in %s: %s, %d°C, humidity %d%%.", city, condition, temp, 40+int(h.Sum32())%45)
}

func fakeOrderStatus(orderId string) string {
	if orderId == "" {
		return "error: order_id is required"
	}
	status := pick(orderId, []string{
		"processing in our warehouse",
		"shipped and in transit with DHL",
		"out for delivery today",
		"delivered and signed for",
		"delayed at customs, new ETA in 2 days",
	})
	h := fnv.New32a()
	h.Write([]byte(orderId + "-eta"))
	eta := time.Now().AddDate(0, 0, 1+int(h.Sum32())%5).Format("Mon, 2 Jan")
	return fmt.Sprintf("Order %s is %s. Estimated delivery: %s.", orderId, status, eta)
}

func fakeKnowledgeBase(query string) string {
	q := strings.ToLower(query)
	snippets := []string{}
	if strings.Contains(q, "traceway") || strings.Contains(q, "observab") || strings.Contains(q, "trace") {
		snippets = append(snippets, "[doc:overview] Traceway is an error tracking and monitoring platform: endpoints, exceptions, logs, metrics, AI traces, and session replay in one self-hostable binary.")
	}
	if strings.Contains(q, "ai") || strings.Contains(q, "conversation") || strings.Contains(q, "llm") {
		snippets = append(snippets, "[doc:ai-tracing] AI calls with gen_ai.* attributes are grouped into conversations via gen_ai.conversation.id; tool calls are parsed from the completion payload and per-user analytics key on user.id.")
	}
	if strings.Contains(q, "return") || strings.Contains(q, "refund") || strings.Contains(q, "policy") {
		snippets = append(snippets, "[doc:returns] Acme shop policy: returns accepted within 30 days of delivery, refunds are processed to the original payment method within 5 business days.")
	}
	if strings.Contains(q, "shipping") || strings.Contains(q, "delivery") {
		snippets = append(snippets, "[doc:shipping] Standard shipping takes 2-5 business days; express is next-day when ordered before 15:00.")
	}
	if len(snippets) == 0 {
		snippets = append(snippets, "[doc:misc] No exact match found. Closest entry: the Acme handbook says to escalate unknown questions to a human agent.")
	}
	return strings.Join(snippets, "\n")
}

// evalArithmetic is a tiny recursive-descent evaluator for + - * / and
// parentheses, so the calculate tool actually computes.
func evalArithmetic(input string) (float64, error) {
	p := &exprParser{src: strings.ReplaceAll(input, " ", "")}
	if p.src == "" {
		return 0, fmt.Errorf("empty expression")
	}
	value, err := p.parseExpr()
	if err != nil {
		return 0, err
	}
	if p.pos != len(p.src) {
		return 0, fmt.Errorf("unexpected character %q at position %d", p.src[p.pos], p.pos)
	}
	return value, nil
}

type exprParser struct {
	src string
	pos int
}

func (p *exprParser) parseExpr() (float64, error) {
	left, err := p.parseTerm()
	if err != nil {
		return 0, err
	}
	for p.pos < len(p.src) && (p.src[p.pos] == '+' || p.src[p.pos] == '-') {
		op := p.src[p.pos]
		p.pos++
		right, err := p.parseTerm()
		if err != nil {
			return 0, err
		}
		if op == '+' {
			left += right
		} else {
			left -= right
		}
	}
	return left, nil
}

func (p *exprParser) parseTerm() (float64, error) {
	left, err := p.parseFactor()
	if err != nil {
		return 0, err
	}
	for p.pos < len(p.src) && (p.src[p.pos] == '*' || p.src[p.pos] == '/') {
		op := p.src[p.pos]
		p.pos++
		right, err := p.parseFactor()
		if err != nil {
			return 0, err
		}
		if op == '*' {
			left *= right
		} else {
			if right == 0 {
				return 0, fmt.Errorf("division by zero")
			}
			left /= right
		}
	}
	return left, nil
}

func (p *exprParser) parseFactor() (float64, error) {
	if p.pos < len(p.src) && p.src[p.pos] == '-' {
		p.pos++
		value, err := p.parseFactor()
		return -value, err
	}
	if p.pos < len(p.src) && p.src[p.pos] == '(' {
		p.pos++
		value, err := p.parseExpr()
		if err != nil {
			return 0, err
		}
		if p.pos >= len(p.src) || p.src[p.pos] != ')' {
			return 0, fmt.Errorf("missing closing parenthesis")
		}
		p.pos++
		return value, nil
	}
	start := p.pos
	for p.pos < len(p.src) && (p.src[p.pos] >= '0' && p.src[p.pos] <= '9' || p.src[p.pos] == '.') {
		p.pos++
	}
	if start == p.pos {
		return 0, fmt.Errorf("expected a number at position %d", start)
	}
	return strconv.ParseFloat(p.src[start:p.pos], 64)
}

func truncate(s string, max int) string {
	if len(s) <= max {
		return s
	}
	return s[:max] + "…"
}

// --- HTTP handler ---

type chatRequest struct {
	SessionId string `json:"sessionId"`
	UserId    string `json:"userId"`
	Messages  []struct {
		Role    string `json:"role"`
		Content string `json:"content"`
	} `json:"messages"`
}

func registerAIChatRoutes(router *gin.Engine, svc *otelService, gateway chatGateway) {
	chat := template.Must(template.New("chat").Parse(string(withTracewayHost(chatHTML))))
	router.SetHTMLTemplate(chat)
	router.GET("/chat", func(c *gin.Context) {
		c.HTML(http.StatusOK, "chat", gateway.model)
	})

	router.POST("/api/ai/chat", func(c *gin.Context) {
		if gateway.apiKey == "" {
			c.JSON(http.StatusServiceUnavailable, gin.H{"error": missingChatKeyMessage()})
			return
		}

		var req chatRequest
		if err := c.ShouldBindJSON(&req); err != nil {
			c.JSON(http.StatusBadRequest, gin.H{"error": err.Error()})
			return
		}
		if req.SessionId == "" || len(req.Messages) == 0 {
			c.JSON(http.StatusBadRequest, gin.H{"error": "sessionId and messages are required"})
			return
		}
		if req.UserId == "" {
			req.UserId = "anonymous"
		}
		last := req.Messages[len(req.Messages)-1]
		if last.Role != "user" || strings.TrimSpace(last.Content) == "" {
			c.JSON(http.StatusBadRequest, gin.H{"error": "the last message must be a non-empty user message"})
			return
		}

		var history []orMessage
		for _, m := range req.Messages[:len(req.Messages)-1] {
			if m.Role == "user" || m.Role == "assistant" {
				history = append(history, textMsg(m.Role, m.Content))
			}
		}

		cc := &chatContext{
			svc:            svc,
			gateway:        gateway,
			conversationId: req.SessionId,
			userId:         req.UserId,
		}

		reply, err := cc.runAgent(c.Request.Context(), mainAgent, last.Content, history)
		if err != nil {
			span := trace.SpanFromContext(c.Request.Context())
			span.RecordError(err)
			c.JSON(http.StatusBadGateway, gin.H{"error": err.Error()})
			return
		}

		c.JSON(http.StatusOK, gin.H{
			"reply":  reply,
			"events": cc.events,
			"model":  gateway.model,
		})
	})
}
