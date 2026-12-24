package migrations

import "testing"

func TestExistingFiltersRemainShared(t *testing.T) {
	target := openMemorySQLite(t)
	exec := func(sql string) {
		t.Helper()
		if _, err := target.Exec(sql); err != nil {
			t.Fatal(err)
		}
	}
	migrate := func(file string) {
		t.Helper()
		data, err := migrationsSqliteFS.ReadFile("sqlite/" + file + ".up.sql")
		if err != nil {
			t.Fatal(err)
		}
		exec(string(data))
	}
	exec(`PRAGMA foreign_keys=ON;
        CREATE TABLE projects (id TEXT PRIMARY KEY);
        CREATE TABLE users (id INTEGER PRIMARY KEY);
        INSERT INTO projects VALUES ('p');
        INSERT INTO users VALUES (1), (2);`)
	migrate("0097_create_saved_filters")
	exec(`INSERT INTO saved_filters(project_id,page,name,query,created_by,created_at,updated_at)
        VALUES ('p','logs','Errors','minSeverity=17',1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP),
               ('p','spans','Slow','minMs=100',NULL,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)`)
	migrate("0103_personal_saved_filters")
	exec(`INSERT INTO saved_filters(project_id,page,name,query,created_by,owner_id,created_at,updated_at)
        VALUES ('p','logs','Errors','service=a',1,1,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP),
               ('p','logs','Errors','service=b',2,2,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)`)
	exec("DELETE FROM users WHERE id=1")
	var shared, personal, unchanged int
	err := target.QueryRow(`SELECT count(*) FILTER (WHERE owner_id IS NULL),
        count(*) FILTER (WHERE owner_id = 2 AND query='service=b'),
        count(*) FILTER (WHERE created_by IS NULL AND (query='minSeverity=17' OR query='minMs=100'))
        FROM saved_filters`).Scan(&shared, &personal, &unchanged)
	if err != nil || shared != 2 || personal != 1 || unchanged != 2 {
		t.Fatalf("shared %d, personal %d, unchanged %d, err %v", shared, personal, unchanged, err)
	}
	var count int
	if err := target.QueryRow("SELECT count(*) FROM saved_filters").Scan(&count); err != nil || count != 3 {
		t.Fatalf("expected three remaining rows, got %d: %v", count, err)
	}
}
