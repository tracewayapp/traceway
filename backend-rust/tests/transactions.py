"""A deferred foreign key fails only after a successful INSERT and response construction."""
import os
import unittest

from cancellation import DatabaseCase
from server import fresh


class Transactions(DatabaseCase):
    def test_commit_failure(self):
        self.c=self.enterContext(fresh())
        self.c.register()
        postgres="POSTGRES_HOST" in os.getenv("TEST_DATABASES","")
        self.sql("""
        CREATE TABLE commit_test_parent(id INTEGER PRIMARY KEY);
        CREATE TABLE commit_test_child(id INTEGER REFERENCES commit_test_parent(id)
            DEFERRABLE INITIALLY DEFERRED);
        """)
        if postgres:
            self.sql("""
            CREATE FUNCTION commit_test() RETURNS TRIGGER LANGUAGE plpgsql AS $$
                BEGIN INSERT INTO commit_test_child VALUES(1); RETURN NEW; END $$;
            CREATE TRIGGER commit_test AFTER INSERT ON saved_filters
                FOR EACH ROW EXECUTE FUNCTION commit_test();
            """)
        else:
            self.sql("""
            CREATE TRIGGER commit_test AFTER INSERT ON saved_filters
                BEGIN INSERT INTO commit_test_child VALUES(1); END;
            """)
        data=dict(name="Errors",query="search=x",page="logs")
        result=self.c.call("POST","saved-filters",data,scoped=True,status=500)
        self.assertEqual(result,b"")
        self.assertEqual(self.sql("SELECT name FROM saved_filters"),[])
        self.assertEqual(self.sql("SELECT id FROM commit_test_child"),[])
        # Go SQLite leaves its writer locked after this injected commit failure.
        # PostgreSQL and the Rust SQLite builds must immediately accept a retry.
        if not (postgres or os.getenv("TEST_COMMIT_RECOVERY")):
            return
        self.sql("INSERT INTO commit_test_parent VALUES(1);")
        self.assertEqual(self.c.call("POST","saved-filters",data,scoped=True,status=201)["name"],"Errors")
        self.assertEqual(self.sql("SELECT id FROM commit_test_child"),["1"])


if __name__=="__main__":
    unittest.main()
