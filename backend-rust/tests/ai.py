import unittest
from server import fresh, PAGE, WINDOW
from traces import batch
def payload():
 b=batch()
 a=b["resourceSpans"][0]["scopeSpans"][0]
 spans=a["spans"][:2]
 for i,span in enumerate(spans):
  fields={"gen_ai.request.model":"m"+str(i),"gen_ai.system":"vendor","gen_ai.operation.name":"chat","gen_ai.conversation.id":"room","user.id":"jo","gen_ai.usage.input_tokens":9,"gen_ai.usage.output_tokens":3,"gen_ai.usage.total_cost":0.5,"gen_ai.prompt":"review code","gen_ai.completion":'{"content":[{"type":"tool_use","name":"lookup"}]}' if i==0 else "done"}
  span.update(name="assistant",kind=3,attributes=[dict(key=k,value={("stringValue" if isinstance(v,str) else "intValue" if isinstance(v,int) else "doubleValue"):v})for k,v in fields.items()])
 a["spans"]=spans
 return b


class Calls(unittest.TestCase):
    def test_grouping(self):
        c = self.enterContext(fresh())
        c.register()
        c.call("PUT","projects",dict(name="Orders",framework="opentelemetry",aiFlaggedLanguages=[],aiFlaggedTerms=["review code"]),scoped=True)
        c.call("POST","otel/v1/traces",payload(),token=c.ingest)
        def post(path,**extra):
            return c.call("POST",path,dict(WINDOW,**PAGE,**extra),scoped=True)
        from server import TRACE, AT, iso
        nodes = post("distributed-traces/"+TRACE,recordedAt=iso(AT))["nodes"]
        self.assertEqual(nodes[0]["traceType"],"ai_trace")
        self.assertEqual(nodes[1]["parentEntitySpanId"],nodes[0]["spanId"])
        group, = post("ai-traces/grouped")["data"]
        self.assertEqual((group["count"],group["totalTokens"],group["totalCost"]),(2,24,1))
        calls = post("ai-traces/trace?traceName=assistant")
        self.assertEqual(calls["stats"]["avgDuration"],50)
        first = next(x for x in calls["data"] if x["isRoot"])
        detail = post("ai-traces/"+first["id"],recordedAt=first["recordedAt"])
        self.assertEqual(detail["conversation"]["input"],"review code")
        self.assertEqual(detail["aiTrace"]["toolNames"],["lookup"])
        self.assertEqual(detail["aiTrace"]["flaggedTerms"],["review code"])
        view = post("ai-conversations/grouped",model="m1",flaggedOnly=True)
        self.assertEqual(view["data"][0]["turns"],2)
        self.assertEqual(view["facets"]["tools"],["lookup"])
        self.assertEqual(view["thresholds"]["p95Cost"],1)
        self.assertFalse(post("ai-conversations/grouped",toolName="other")["data"])
        conversation = post("ai-conversations/conversation",conversationId="room")
        self.assertEqual(conversation["data"][1]["output"],"done")
        self.assertEqual(conversation["stats"]["toolCallCount"],1)
        row, = post("ai-users/grouped")["data"]
        self.assertEqual((row["userId"],row["flaggedConversationCount"],row["totalCalls"]),("jo",1,2))

    def test_a_cost_that_is_no_number(self):
        """The call has no cost then, and the upload is stored."""
        c = self.enterContext(fresh())
        c.register()
        batch = payload()
        for attribute in batch["resourceSpans"][0]["scopeSpans"][0]["spans"][0]["attributes"]:
            if attribute["key"] == "gen_ai.usage.total_cost":
                attribute["value"] = dict(doubleValue="NaN")
        c.call("POST","otel/v1/traces",batch,token=c.ingest)
        group, = c.call("POST","ai-traces/grouped",dict(WINDOW,**PAGE),scoped=True)["data"]
        self.assertEqual((group["count"],group["totalCost"]),(2,0.5))


if __name__ == "__main__":
    unittest.main()
