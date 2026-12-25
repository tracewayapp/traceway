"""The local logql CLI and server branches are the supplemental references."""
import unittest
import os
import cli


class LogQL(unittest.TestCase):
    def test_streams(self):
        c = cli.Cli("test_queries")
        c.setUp()
        self.addCleanup(c.doCleanups)
        if os.environ["CLI"].endswith("traceway-write"):
            os.environ["WRITE_CLI"] = os.environ["CLI"]
            c.login(write=True)
        else:
            c.login()
        c.cli("projects","use",c.c.project)
        q = ["logs","query","--logql",'{service_name="orders"} | regexp "Order (?P<n>[0-9])"']
        for flag, val in [("--limit","5001"),("--page","1"),("--service","orders")]:
            self.assertEqual(c.cli(*q, flag,val,code=2),"usage_error")
        self.assertEqual(c.cli("logs","query","--limit","1",code=2),"usage_error")
        for direction,index in [("desc","3"),("asc","0")]:
            data = c.cli(*q,"--sort-direction",direction,"--limit","1")["data"]
            self.assertEqual(data["encodingFlags"],["categorize-labels"])
            stream, = data["result"]
            self.assertEqual(stream["stream"],dict(service_name="orders"))
            entry, = stream["values"]
            self.assertEqual(entry[1],"Order "+index)
            self.assertEqual(entry[2]["parsed"],dict(n=index))
            self.assertEqual(entry[2]["structuredMetadata"]["ms"],index)
        table=c.cli(*q,"--limit","1","--output","table")
        self.assertEqual(table.splitlines()[0].split(),["TIMESTAMP","LEVEL","SERVICE","LINE"])
        self.assertTrue(table.strip().endswith("Order 3"))
        metric=c.cli("logs","query","--logql",'sum(count_over_time({service_name="orders"}[1h]))',"--step","1m")
        self.assertEqual(metric["data"]["resultType"],"matrix")
        self.assertEqual(metric["data"]["result"][0]["values"][-1][1],"4")


if __name__=="__main__":
    unittest.main()
