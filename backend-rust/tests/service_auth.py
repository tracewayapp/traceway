"""Non-dashboard authentication across the Go route inventory."""
import secrets
import unittest
from route_catalog import entries
from server import fresh


class Credentials(unittest.TestCase):
    def test_isolation(self):
        c=self.enterContext(fresh(HEALTH_DEEP_TOKEN=secrets.token_hex(24),
                                  SYNTHETICS_RUNNER_SECRET=secrets.token_hex(24)))
        c.register()
        expected={"UseRunnerAuth":{"error":"Invalid runner secret"},
                  "UseHealthDeepToken":{"error":"Invalid health token"},
                  "UseClientAuth":b"", "UseSourceMapAuth":b"", "UseSetupAuth":b""}
        seen=0
        for route,_,chain in entries():
            guard=next((k for k in chain if k in expected),None)
            if not guard:
                continue
            method,path=route.split()
            for token in ("",c.token,"invalid"):
                with self.subTest(route=route,credential="missing" if not token else "wrong"):
                    c.conn.close()
                    reply=c.call(method,path[5:].replace(":runId","1"),token=token,status=401)
                    self.assertEqual(reply,expected[guard])
            seen+=1
        self.assertEqual(seen,16)

    def test_disabled(self):
        c=self.enterContext(fresh())
        self.assertEqual(c.call("GET","health/deep",status=401),
            {"error":"The deep health endpoint is disabled: set HEALTH_DEEP_TOKEN"})
        self.assertEqual(c.call("POST","runners/poll",status=401),
            {"error":"Runner support is not enabled on this instance: set SYNTHETICS_RUNNER_SECRET"})


if __name__=="__main__":
    unittest.main()
