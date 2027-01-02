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
	"go.opentelemetry.io/otel/codes"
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
	openRouter := loadChatGateway()
	if openRouter.system != "openrouter" || openRouter.model != "openrouter/custom" {
		t.Fatal("a Hopscotch model without a key should not affect OpenRouter")
	}

	t.Setenv("TRUSTEDROUTER_API_KEY", "trustedrouter-key")
	t.Setenv("TRUSTEDROUTER_MODEL", "trustedrouter/custom")
	if loadChatGateway() != openRouter {
		t.Fatal("configuring TrustedRouter should leave OpenRouter's key, endpoint and model unchanged")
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
	t.Setenv("TRUSTEDROUTER_API_KEY", "trustedrouter-key")
	want := chatGateway{
		system:   "trustedrouter",
		endpoint: "https://api.trustedrouter.com/v1/chat/completions",
		apiKey:   "trustedrouter-key",
		model:    "deepseek/deepseek-v4-flash",
	}
	gateway := loadChatGateway()
	if gateway != want {
		t.Fatalf("gateway for %s = %s %s, want TrustedRouter with its default model", gateway.system, gateway.endpoint, gateway.model)
	}
	testChat(t, gateway, "", `"usage":{"cost_microdollars":1250,"total_cost_microdollars":1250}`)

	t.Setenv("AIAPI_NETWORK_API_KEY", "aiapi-network-key")
	t.Setenv("AIAPI_NETWORK_MODEL", "aiapi/custom")
	if loadChatGateway() != gateway {
		t.Fatal("configuring AI API should leave TrustedRouter's key, endpoint and model unchanged")
	}
	t.Setenv("TRUSTEDROUTER_MODEL", "z-ai/glm-5.3")
	if g := loadChatGateway(); g.model != "z-ai/glm-5.3" {
		t.Fatalf("model = %q, want TRUSTEDROUTER_MODEL", g.model)
	}
}

func TestAIAPIGateway(t *testing.T) {
	clearChatEnv(t)
	t.Setenv("AIAPI_NETWORK_API_KEY", "aiapi-network-key")
	want := chatGateway{
		system:   "aiapi-network",
		endpoint: "https://api.aiapi.network/v1/chat/completions",
		apiKey:   "aiapi-network-key",
		model:    "deepseek-v4.1-flash",
	}
	gateway := loadChatGateway()
	if gateway != want {
		t.Fatalf("gateway for %s = %s %s, want AI API with its default model", gateway.system, gateway.endpoint, gateway.model)
	}
	testChat(t, gateway, "", `"usage":{"cost_usd":0.00125}`)

	t.Setenv("GMI_API_KEY", "gmi-key")
	t.Setenv("GMI_MODEL", "gmi/custom")
	if loadChatGateway() != gateway {
		t.Fatal("configuring GMI Cloud should leave AI API's key, endpoint and model unchanged")
	}
	t.Setenv("AIAPI_NETWORK_MODEL", "deepseek-v4-pro")
	want.model = "deepseek-v4-pro"
	if loadChatGateway() != want {
		t.Fatal("AIAPI_NETWORK_MODEL should override only AI API's model")
	}
}

func TestGMICloudGateway(t *testing.T) {
	clearChatEnv(t)
	t.Setenv("GMI_API_KEY", "gmi-key")
	want := chatGateway{
		system:   "gmicloud",
		endpoint: "https://api.gmi-serving.com/v1/chat/completions",
		apiKey:   "gmi-key",
		model:    "deepseek-ai/DeepSeek-V4.1-Flash",
	}
	gateway := loadChatGateway()
	if gateway != want {
		t.Fatal("expected GMI Cloud with its default model and test key")
	}
	testChat(t, gateway, "traceway devtesting-embedded", `"usage":{"cost":0.00125}`)

	t.Setenv("GMI_MODEL", "gmi/custom")
	want.model = "gmi/custom"
	if loadChatGateway() != want {
		t.Fatal("GMI_MODEL should override only GMI Cloud's model")
	}
}

func TestInfronGateway(t *testing.T) {
	clearChatEnv(t)
	t.Setenv("GMI_MODEL", "gmi/custom")
	t.Setenv("INFRON_API_KEY", "infron-key")
	want := chatGateway{
		system:   "infron",
		endpoint: "https://llm.onerouter.pro/v1/chat/completions",
		apiKey:   "infron-key",
		model:    "qwen/qwen3.6-plus",
	}
	gateway := loadChatGateway()
	if gateway != want {
		t.Fatal("expected Infron with its own key and default model")
	}
	testChat(t, gateway, "traceway devtesting-embedded", `"usage":{"total_tokens":12},"cost":0.00125`)

	t.Setenv("INFRON_MODEL", "openai/gpt-4o-mini")
	want.model = "openai/gpt-4o-mini"
	if loadChatGateway() != want {
		t.Fatal("INFRON_MODEL should preserve the full model ID")
	}
	t.Setenv("GMI_API_KEY", "gmi-key")
	if g := loadChatGateway(); g.system != "gmicloud" || g.apiKey != "gmi-key" || g.model != "gmi/custom" {
		t.Fatal("Infron should not replace an existing GMI Cloud configuration")
	}
}

func TestInfronCost(t *testing.T) {
	for _, tt := range []struct {
		system, body string
		want         float64
		present      bool
	}{
		{"infron", `{"cost":0}`, 0, true},
		{"infron", `{"cost":0.002,"usage":{"cost":1}}`, 0.002, true},
		{"infron", `{"usage":{"total_tokens":12}}`, 0, false},
		{"infron", `{"cost":null}`, 0, false},
		{"infron", `{"cost":-1}`, 0, false},
		{"infron", `{"cost":"unknown"}`, 0, false},
		{"openrouter", `{"cost":1}`, 0, false},
		{"openrouter", `{"cost":{"amount":42},"usage":{"cost":0.01}}`, 0.01, true},
	} {
		var resp orResponse
		if err := json.Unmarshal([]byte(tt.body), &resp); err != nil {
			t.Fatal(err)
		}
		if got, ok := resp.totalCost(tt.system); got != tt.want || ok != tt.present {
			t.Errorf("%s %s: cost = (%g, %t), want (%g, %t)", tt.system, tt.body, got, ok, tt.want, tt.present)
		}
	}
}

func TestChatUsageCost(t *testing.T) {
	for _, tt := range []struct {
		system, usage string
		want          float64
		present       bool
	}{
		{"aiapi-network", `{"cost":0.01,"cost_usd":1}`, 0.01, true},
		{"aiapi-network", `{"cost":0,"cost_usd":1}`, 0, true},
		{"aiapi-network", `{"cost_usd":0}`, 0, true},
		{"aiapi-network", `{}`, 0, false},
		{"aiapi-network", `{"cost_usd":null}`, 0, false},
		{"aiapi-network", `{"cost_usd":"unknown"}`, 0, false},
		{"aiapi-network", `{"cost_usd":-1}`, 0, false},
		{"openrouter", `{"cost_usd":1}`, 0, false},
		{"openrouter", `{"cost":0.02,"cost_usd":"unknown"}`, 0.02, true},
		{"trustedrouter", `{"total_cost_microdollars":0,"cost":1,"cost_usd":2}`, 0, true},
		{"trustedrouter", `{"cost":0.03,"cost_usd":1}`, 0.03, true},
	} {
		var resp orResponse
		if err := json.Unmarshal([]byte(tt.usage), &resp.Usage); err != nil {
			t.Fatalf("%s usage %s: %v", tt.system, tt.usage, err)
		}
		if got, ok := resp.totalCost(tt.system); got != tt.want || ok != tt.present {
			t.Errorf("%s usage %s: cost = (%g, %t), want (%g, %t)", tt.system, tt.usage, got, ok, tt.want, tt.present)
		}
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
	if w.Code != http.StatusServiceUnavailable || !strings.Contains(w.Body.String(), "HOPSCOTCH_API_KEY") ||
		!strings.Contains(w.Body.String(), "TRUSTEDROUTER_API_KEY") ||
		!strings.Contains(w.Body.String(), "AIAPI_NETWORK_API_KEY") ||
		!strings.Contains(w.Body.String(), "GMI_API_KEY") ||
		!strings.Contains(w.Body.String(), "INFRON_API_KEY") {
		t.Fatalf("missing key response = %d %s", w.Code, w.Body)
	}
}

func TestChatGatewayFailures(t *testing.T) {
	const key = "test-gateway-secret"
	other := httptest.NewServer(http.HandlerFunc(func(http.ResponseWriter, *http.Request) {
		t.Error("chat request followed a redirect to another origin")
	}))
	defer other.Close()

	for _, tt := range []struct {
		name     string
		status   int
		location string
		body     string
	}{
		{"redirect", http.StatusTemporaryRedirect, other.URL, ""},
		{"malformed redirect", http.StatusPermanentRedirect, "/%zz/" + key, ""},
		{"unauthorized", http.StatusUnauthorized, "", `{"error":{"message":"invalid key: ` + key + `"}}`},
		{"error in success response", http.StatusOK, "", `{"error":{"message":"invalid key: ` + key + `"}}`},
		{"malformed", http.StatusOK, "", "unexpected response: " + key},
		{"missing choices", http.StatusOK, "", `{"message":"` + key + `"}`},
	} {
		t.Run(tt.name, func(t *testing.T) {
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if tt.location != "" {
					w.Header().Set("Location", tt.location)
				}
				w.WriteHeader(tt.status)
				io.WriteString(w, tt.body)
			}))
			defer server.Close()
			recorder := tracetest.NewSpanRecorder()
			tp := sdktrace.NewTracerProvider(sdktrace.WithSpanProcessor(recorder))
			defer tp.Shutdown(t.Context())
			cc := chatContext{
				svc:     &otelService{tr: tp.Tracer("test")},
				gateway: chatGateway{system: "aiapi-network", endpoint: server.URL, apiKey: key, model: "test"},
			}
			_, err := cc.callGateway(t.Context(), mainAgent, []orMessage{textMsg("user", "hi")})
			if err == nil || strings.Contains(err.Error(), key) {
				t.Fatal("expected a gateway error without the API key")
			}
			spans := recorder.Ended()
			if len(spans) != 1 || spans[0].Status().Code != codes.Error || strings.Contains(spans[0].Status().Description, key) {
				t.Fatal("expected a single failed chat span without the API key in its status")
			}
		})
	}
}

func TestHopscotchChat(t *testing.T) {
	clearChatEnv(t)
	t.Setenv("HOPSCOTCH_API_KEY", "hopscotch-test-key")
	want := chatGateway{
		system:   "hopscotch",
		endpoint: "https://api.hopscotchlabs.ai/v1/chat/completions",
		apiKey:   "hopscotch-test-key",
		model:    "z-ai/glm-5.3",
	}
	gateway := loadChatGateway()
	if gateway != want {
		t.Fatal("expected Hopscotch with its default model and test key")
	}
	testChat(t, gateway, "traceway devtesting-embedded", `"usage":{"cost":0.00125}`)
}

func testChat(t *testing.T, gateway chatGateway, wantTitle, responseFields string) {
	t.Helper()
	model := gateway.model
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost || r.Header.Get("Authorization") != "Bearer "+gateway.apiKey {
			t.Errorf("expected a POST with the %s key", gateway.system)
		}
		if got := r.Header.Get("X-Title"); got != wantTitle {
			t.Errorf("X-Title = %q, want %q", got, wantTitle)
		}
		var req orRequest
		if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.Model != model || len(req.Tools) == 0 {
			t.Errorf("expected a chat request with the default model and tools, got model %q, err %v", req.Model, err)
		}
		if gateway.system == "infron" && !req.Usage.Include {
			t.Error("Infron needs usage.include for per-request costs")
		}
		wantMaxTokens := 0
		if gateway.system == "aiapi-network" {
			wantMaxTokens = 2000
		}
		if req.MaxTokens != wantMaxTokens {
			t.Errorf("%s max_tokens = %d, want %d", gateway.system, req.MaxTokens, wantMaxTokens)
		}
		io.WriteString(w, `{"choices":[{"message":{"role":"assistant","content":"hello"},"finish_reason":"stop"}],`+responseFields+`}`)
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
	if provider, _ := attrs.Value("gen_ai.system"); provider.AsString() != gateway.system {
		t.Fatalf("gen_ai.system = %q, want %s", provider.AsString(), gateway.system)
	}
	if got, _ := attrs.Value("gen_ai.request.model"); got.AsString() != model {
		t.Fatalf("gen_ai.request.model = %q, want %q", got.AsString(), model)
	}
	if cost, ok := attrs.Value("gen_ai.usage.total_cost"); !ok || cost.AsFloat64() != 0.00125 {
		t.Fatalf("gen_ai.usage.total_cost = %v, want 0.00125 USD", cost.AsInterface())
	}
}
