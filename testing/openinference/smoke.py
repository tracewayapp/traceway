# /// script
# requires-python = ">=3.10"
# dependencies = [
#   "openinference-instrumentation-openai==0.1.77", "openinference-instrumentation==0.1.83",
#   "openai==2.29.0", "httpx==0.28.1", "opentelemetry-exporter-otlp-proto-http==1.45.2",
# ]
# ///
"""Run with uv run smoke.py against a test project. Set TRACEWAY_URL, TRACEWAY_PROJECT_ID,
TRACEWAY_PROJECT_TOKEN (ingest), and TRACEWAY_READ_TOKEN (dashboard reads).
The provider response is deterministic. Instrumentation, export and dashboard reads are real.
"""

import json
import os
from datetime import datetime, timedelta, timezone
from uuid import uuid4

import httpx
from openai import OpenAI
from openinference.instrumentation import OITracer, TraceConfig, using_attributes
from openinference.instrumentation.openai import OpenAIInstrumentor
from opentelemetry.exporter.otlp.proto.http.trace_exporter import OTLPSpanExporter
from opentelemetry.sdk.resources import Resource
from opentelemetry.sdk.trace import TracerProvider
from opentelemetry.sdk.trace.export import SimpleSpanProcessor

MODEL = "gpt-4o"
QUESTION = "Look up the opening time."
CALL = {
    "id": "call_1",
    "type": "function",
    "function": {"name": "lookup_hours", "arguments": '{"day":"Monday"}'},
}


def model_response(request):
    assert json.loads(request.content)["messages"][-1]["content"] == QUESTION
    return httpx.Response(
        200,
        json={
            "id": "chatcmpl-demo",
            "object": "chat.completion",
            "created": 1,
            "model": MODEL,
            "choices": [
                {
                    "index": 0,
                    "finish_reason": "tool_calls",
                    "message": {"role": "assistant", "content": None, "tool_calls": [CALL]},
                }
            ],
            "usage": {"prompt_tokens": 13, "completion_tokens": 7, "total_tokens": 20},
        },
    )


def run_agent(provider, session, mode):
    config = TraceConfig(enable_genai_semconv=(mode == "dual"))
    tracer = OITracer(provider.get_tracer("hours-agent"), config=config)
    instrumentor = OpenAIInstrumentor()
    instrumentor.instrument(tracer_provider=provider, config=config)
    try:
        with (
            OpenAI(
                api_key="local-test",
                http_client=httpx.Client(transport=httpx.MockTransport(model_response)),
            ) as client,
            using_attributes(session_id=session, user_id="test-customer"),
            tracer.start_as_current_span("hours agent", openinference_span_kind="agent") as root,
        ):
            with tracer.start_as_current_span("read handbook", openinference_span_kind="retriever"):
                context = "Hours depend on the day."
            response = client.chat.completions.create(
                model=MODEL,
                messages=[
                    {"role": "system", "content": context},
                    {"role": "user", "content": QUESTION},
                ],
                tools=[
                    {
                        "type": "function",
                        "function": {
                            "name": "lookup_hours",
                            "parameters": {
                                "type": "object",
                                "properties": {"day": {"type": "string"}},
                            },
                        },
                    }
                ],
            )
            call = response.choices[0].message.tool_calls[0]
            with tracer.start_as_current_span(
                call.function.name, openinference_span_kind="tool"
            ) as tool:
                tool.set_output({"Monday": "09:00"}[json.loads(call.function.arguments)["day"]])
            return format(root.get_span_context().trace_id, "032x")
    finally:
        instrumentor.uninstrument()


def verify(api, session, trace_id, mode):
    now = datetime.now(timezone.utc)
    window = {
        "fromDate": (now - timedelta(minutes=5)).isoformat(),
        "toDate": (now + timedelta(minutes=1)).isoformat(),
    }
    spans = (
        api.post(
            "spans/search",
            json={**window, "traceId": trace_id, "pagination": {"page": 1, "pageSize": 10}},
        )
        .raise_for_status()
        .json()["data"]
    )
    assert len(spans) == 4, spans
    (root,) = [s for s in spans if not s.get("parentSpanId")]
    assert root["name"] == "hours agent"
    assert all(s["parentSpanId"] == root["spanId"] for s in spans if s != root)
    detail = (
        api.post("ai-conversations/conversation", json={**window, "conversationId": session})
        .raise_for_status()
        .json()
    )
    (turn,) = detail["data"]
    assert turn["traceId"] == trace_id and turn["spanId"] in {s["spanId"] for s in spans}
    attributes = (
        api.get(
            f"spans/traces/{trace_id}/spans/{turn['spanId']}/attributes",
            params={"at": turn["recordedAt"]},
        )
        .raise_for_status()
        .json()["attributes"]
    )
    assert attributes["openinference.span.kind"] == "LLM"
    assert ("gen_ai.request.model" in attributes) == (mode == "dual")
    assert (turn["model"], turn["provider"], turn["userId"]) == (MODEL, "openai", "test-customer")
    assert (turn["inputTokens"], turn["outputTokens"], detail["stats"]["totalTokens"]) == (
        13,
        7,
        20,
    )
    assert (detail["stats"]["turns"], detail["stats"]["toolCallCount"], turn["toolNames"]) == (
        1,
        1,
        ["lookup_hours"],
    )
    question = json.loads(turn["input"])[-1]
    assert question["role"] == "user" and question["parts"][0]["content"] == QUESTION
    call = json.loads(turn["output"])[0]["parts"][0]
    assert (call["type"], call["name"], call["id"]) == ("tool_call", "lookup_hours", "call_1")
    print(f"{mode}: 4 linked spans, 1 turn, 20 tokens, 1 tool call; conversation {session}")


def verify_genai(provider, api):
    session = f"smoke-genai-{uuid4()}"
    tracer = provider.get_tracer("genai-smoke")
    for capture in (True, False):
        attrs = {
            "gen_ai.operation.name": "chat",
            "gen_ai.provider.name": "openai",
            "gen_ai.request.model": MODEL,
            "gen_ai.usage.input_tokens": 13,
            "gen_ai.usage.output_tokens": 7,
            "gen_ai.usage.input_cost": 0.001,
            "gen_ai.usage.output_cost": 0.002,
            "gen_ai.conversation.id": session,
        }
        if capture:
            attrs["gen_ai.input.messages"] = [
                {"role": "user", "parts": [{"type": "text", "content": QUESTION}]}
            ]
            attrs["gen_ai.output.messages"] = [
                {
                    "role": "assistant",
                    "parts": [
                        {
                            "type": "tool_call",
                            "name": "lookup_hours",
                            "id": "call_1",
                            "arguments": {"day": "Monday"},
                        }
                    ],
                }
            ]
        with tracer.start_as_current_span("genai smoke", attributes=attrs):
            pass
    detail = (
        api.post("ai-conversations/conversation", json={"conversationId": session})
        .raise_for_status()
        .json()
    )
    captured, metadata_only = detail["data"]
    assert json.loads(captured["input"])[0]["parts"][0]["content"] == QUESTION
    assert captured["toolNames"] == ["lookup_hours"] and captured["toolCallCount"] == 1
    assert (
        not metadata_only["input"]
        and not metadata_only["output"]
        and metadata_only["totalTokens"] == 20
    )
    assert detail["stats"]["totalTokens"] == 40 and abs(detail["stats"]["totalCost"] - 0.006) < 1e-8
    print(
        f"genai: structured chat and metadata-only call, 40 tokens, $0.006; conversation {session}"
    )


def main():
    url = os.environ["TRACEWAY_URL"].rstrip("/") + "/api/"
    provider = TracerProvider(resource=Resource.create({"service.name": "openinference-smoke"}))
    provider.add_span_processor(
        SimpleSpanProcessor(
            OTLPSpanExporter(
                endpoint=url + "otel/v1/traces",
                headers={"Authorization": "Bearer " + os.environ["TRACEWAY_PROJECT_TOKEN"]},
            )
        )
    )
    try:
        with httpx.Client(
            base_url=url,
            params={"projectId": os.environ["TRACEWAY_PROJECT_ID"]},
            headers={"Authorization": "Bearer " + os.environ["TRACEWAY_READ_TOKEN"]},
        ) as api:
            for mode in ("openinference", "dual"):
                session = f"smoke-{mode}-{uuid4()}"
                verify(api, session, run_agent(provider, session, mode), mode)
            verify_genai(provider, api)
    finally:
        provider.shutdown()


if __name__ == "__main__":
    main()
