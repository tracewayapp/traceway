"""Simulate pending and in-flight deliveries, including Go rows without project_id."""
from contextlib import closing
import json
import os
import sqlite3
import subprocess
import unittest
from server import fresh


class DatabaseCase(unittest.TestCase):
    def sql(self, sql):
        config = json.loads(os.getenv("TEST_DATABASES","{}"))
        if config.get("DB_TYPE")=="postgres":
            env = dict(os.environ, PGPASSWORD=config["POSTGRES_PASSWORD"])
            out = subprocess.check_output(["psql","-XqAt","-v","ON_ERROR_STOP=1",
                "-h",config["POSTGRES_HOST"],"-p",config["POSTGRES_PORT"],
                "-U",config["POSTGRES_USERNAME"],"-d",config["POSTGRES_DATABASE"]],
                input=sql, text=True, env=env)
            return out.splitlines()
        with closing(sqlite3.connect(self.c.directory/"traceway.db")) as db, db:
            if sql.startswith("SELECT"):
                return [str(row[0]) for row in db.execute(sql)]
            db.executescript(sql)


class Cancellation(DatabaseCase):
    def test_outbox(self):
        self.c=self.enterContext(fresh())
        org=self.c.register()["organizations"][0]["id"]
        project=self.c.project
        self.sql(f"""
        INSERT INTO pages(id,organization_id,project_id,last_event_at,created_at,updated_at)
            VALUES(42,{org},'{project}',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP);
        INSERT INTO page_notifications(id,page_id,created_at) VALUES(7,42,CURRENT_TIMESTAMP);
        INSERT INTO notification_outbox(kind,status,adapter_type,cancel_key,project_id,page_notification_id,
            next_attempt_at,created_at,claimed_at) VALUES
        ('page','sending','email','page:42',NULL,7,'2099-01-01',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP),
        ('page','pending','email','page:42',NULL,NULL,'2099-01-01',CURRENT_TIMESTAMP,NULL),
        ('page','pending','email','page:43',NULL,NULL,'2099-01-01',CURRENT_TIMESTAMP,NULL),
        ('rule','sending','email','','{project}',NULL,'2099-01-01',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP),
        ('rule','sent','email','','{project}',NULL,'2099-01-01',CURRENT_TIMESTAMP,NULL);
        """)
        query="SELECT status || CASE WHEN sent_at IS NULL THEN '' ELSE '+' END FROM notification_outbox ORDER BY id"
        self.c.call("POST","pages/42/acknowledge",{},scoped=True)
        self.assertEqual(self.sql(query),["cancelled+","cancelled+","pending","sending","sent"])
        self.assertEqual(self.sql("SELECT status FROM page_notifications WHERE sent_at IS NOT NULL"),["cancelled"])
        self.sql("""INSERT INTO notification_outbox(kind,status,adapter_type,cancel_key,next_attempt_at,created_at)
                    VALUES('page','pending','email','page:42','2099-01-01',CURRENT_TIMESTAMP);""")
        self.c.call("DELETE","projects",dict(name="Orders"),scoped=True)
        self.assertEqual(self.sql(query),["cancelled+","cancelled+","pending","cancelled+","sent","cancelled+"])


if __name__=="__main__":
    unittest.main()
