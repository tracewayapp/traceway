package main

import (
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"

	"github.com/gin-gonic/gin"
	"go.opentelemetry.io/otel/attribute"
	sdktrace "go.opentelemetry.io/otel/sdk/trace"
	"go.opentelemetry.io/otel/sdk/trace/tracetest"
)

func clearChatEnv(t *testing.T) {
	t.Helper()
	for _, p := range chatProviders {
		t.Setenv(p.envPrefix+"_API_KEY", "")
		t.Setenv(p.envPrefix+"_MODEL", "")
	}
}

func TestChatProviderPrecedence(t *testing.T) {
	clearChatEnv(t)
	t.Setenv("OPENROUTER_API_KEY", "openrouter-key")
	t.Setenv("OPENROUTER_MODEL", "openrouter/custom")
	t.Setenv("HOPSCOTCH_MODEL", "hopscotch/custom")
	if g := loadChatGateway(); g.system != "openrouter" || g.model != "openrouter/custom" {
		t.Fatal("a Hopscotch model without a key should not affect OpenRouter")
	}

	t.Setenv("HOPSCOTCH_API_KEY", "hopscotch-key")
	if g := loadChatGateway(); g.system != "hopscotch" || g.model != "hopscotch/custom" || g.apiKey != "hopscotch-key" {
		t.Fatal("Hopscotch should take precedence over OpenRouter and use its own model and key")
	}

	t.Setenv("ATLASCLOUD_API_KEY", "atlas-key")
	if g := loadChatGateway(); g.system != "atlascloud" || g.model != "deepseek-ai/deepseek-v4-flash" || g.apiKey != "atlas-key" {
		t.Fatal("Atlas Cloud should take precedence over Hopscotch and use its own default model and key")
	}
}

func TestTrustedRouterGateway(t *testing.T) {
	clearChatEnv(t)
	t.Setenv("OPENROUTER_API_KEY", "openrouter-key")
	t.Setenv("TRUSTEDROUTER_API_KEY", "trustedrouter-key")
	want := chatGateway{
		system:   "trustedrouter",
		endpoint: "https://api.trustedrouter.com/v1/chat/completions",
		apiKey:   "trustedrouter-key",
		model:    "deepseek/deepseek-v4-flash",
	}
	if g := loadChatGateway(); g != want {
		t.Fatalf("gateway for %s = %s %s, want TrustedRouter with its default model", g.system, g.endpoint, g.model)
	}

	t.Setenv("TRUSTEDROUTER_MODEL", "z-ai/glm-5.3")
	if g := loadChatGateway(); g.model != "z-ai/glm-5.3" {
		t.Fatalf("model = %q, want TRUSTEDROUTER_MODEL", g.model)
	}
}

func TestMartLLMKeepsOldUberLLMKey(t *testing.T) {
	clearChatEnv(t)
	t.Setenv("UBERLLM_API_KEY", "old-key")
	if g := loadChatGateway(); g.system != "martllm" || g.apiKey != "old-key" || g.endpoint != "https://api.martllm.com/v1/chat/completions" {
		t.Fatal("an existing UBERLLM_API_KEY should route to MartLLM")
	}
	t.Setenv("MARTLLM_API_KEY", "new-key")
	t.Setenv("MARTLLM_MODEL", "deepseek/deepseek-v4-pro")
	if g := loadChatGateway(); g.apiKey != "new-key" || g.model != "deepseek/deepseek-v4-pro" {
		t.Fatal("MARTLLM_API_KEY and MARTLLM_MODEL should win over the old name")
	}
}

func TestChatWithoutKey(t *testing.T) {
	clearChatEnv(t)
	router := gin.New()
	registerAIChatRoutes(router, nil, loadChatGateway())
	w := httptest.NewRecorder()
	router.ServeHTTP(w, httptest.NewRequest(http.MethodPost, "/api/ai/chat", nil))
	if w.Code != http.StatusServiceUnavailable || !strings.Contains(w.Body.String(), "HOPSCOTCH_API_KEY") {
		t.Fatalf("missing key response = %d %s", w.Code, w.Body)
	}
}

func TestHopscotchChat(t *testing.T) {
	clearChatEnv(t)
	t.Setenv("HOPSCOTCH_API_KEY", "hopscotch-test-key")
	gateway := loadChatGateway()
	if gateway.endpoint != "https://api.hopscotchlabs.ai/v1/chat/completions" {
		t.Fatalf("unexpected Hopscotch endpoint %q", gateway.endpoint)
	}

	const model = "z-ai/glm-5.3"
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost || r.Header.Get("Authorization") != "Bearer hopscotch-test-key" {
			t.Error("expected a POST with the Hopscotch key")
		}
		var req orRequest
		if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.Model != model || len(req.Tools) == 0 {
			t.Errorf("expected a chat request with the default model and tools, got model %q, err %v", req.Model, err)
		}
		io.WriteString(w, `{"choices":[{"message":{"role":"assistant","content":"hello"},"finish_reason":"stop"}]}`)
	}))
	defer server.Close()
	gateway.endpoint = server.URL

	recorder := tracetest.NewSpanRecorder()
	tp := sdktrace.NewTracerProvider(sdktrace.WithSpanProcessor(recorder))
	defer tp.Shutdown(t.Context())
	router := gin.New()
	registerAIChatRoutes(router, &otelService{tr: tp.Tracer("test")}, gateway)
	w := httptest.NewRecorder()
	router.ServeHTTP(w, httptest.NewRequest(http.MethodGet, "/chat", nil))
	if w.Code != http.StatusOK || !strings.Contains(w.Body.String(), `id="model">`+model+`</span>`) || strings.Contains(w.Body.String(), gateway.apiKey) {
		t.Fatal("the chat page should show the configured model without exposing the API key")
	}

	w = httptest.NewRecorder()
	body := strings.NewReader(`{"sessionId":"test","messages":[{"role":"user","content":"hi"}]}`)
	router.ServeHTTP(w, httptest.NewRequest(http.MethodPost, "/api/ai/chat", body))
	var reply struct{ Model, Reply string }
	if err := json.Unmarshal(w.Body.Bytes(), &reply); err != nil || w.Code != http.StatusOK || reply.Model != model || reply.Reply != "hello" {
		t.Fatalf("chat response = %d %s", w.Code, w.Body)
	}

	spans := recorder.Ended()
	if len(spans) != 1 {
		t.Fatalf("got %d spans, want one chat span", len(spans))
	}
	attrs := attribute.NewSet(spans[0].Attributes()...)
	if provider, _ := attrs.Value("gen_ai.system"); provider.AsString() != "hopscotch" {
		t.Fatalf("gen_ai.system = %q, want hopscotch", provider.AsString())
	}
}
