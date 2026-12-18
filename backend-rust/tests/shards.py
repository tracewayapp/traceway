"""Start two independent processes over the same disposable external databases."""
import json
import os
import subprocess
import time
from unittest.mock import patch
import unittest

from server import fresh


class Leases(unittest.TestCase):
    def test_share_and_release(self):
        env=json.loads(os.environ["TEST_DATABASES"])
        def query(sql):
            return subprocess.check_output(["psql","-X","-At","-h",env["POSTGRES_HOST"],
                 "-p",env["POSTGRES_PORT"],"-U",env["POSTGRES_USERNAME"],"-d",env["POSTGRES_DATABASE"],
                 "-c",sql],env=dict(os.environ,PGPASSWORD=env["POSTGRES_PASSWORD"]),text=True).strip()
        def wait(counts):
            for _ in range(80):
                actual=query("SELECT count(*) FROM slo_shard_leases WHERE expires_at>now() GROUP BY owner ORDER BY 1").splitlines()
                if actual==counts:
                    return
                time.sleep(.25)
            self.assertEqual(actual,counts)
        with fresh(SLO_POLL_SECONDS="5") as first:
            first.register()
            wait(["64"])
            peer=os.getenv("SHARD_PEER",os.environ["SERVER"])
            with patch.dict(os.environ,SERVER=peer),fresh(SLO_POLL_SECONDS="5"):
                wait(["32","32"])
                self.assertEqual(query("SELECT count(*) FROM slo_workers"),"2")
            self.assertEqual(query("SELECT count(*) FROM slo_workers"),"1")
            wait(["64"])
        self.assertEqual(query("SELECT count(*) FROM slo_workers"),"0")
        self.assertEqual(query("SELECT count(*) FROM slo_shard_leases"),"0")
