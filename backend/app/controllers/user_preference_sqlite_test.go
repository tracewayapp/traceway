//go:build !transactional_pg && !telemetry_ch && !telemetry_duckdb

package controllers

import (
	"database/sql"
	"net/http"
	"strconv"
	"testing"

	"github.com/gin-gonic/gin"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/dbtest"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
)

type userPreferenceFixture struct {
	*sdkConfigFixture
	user, other int
}

// Requests act as the first user unless ?as= names another one; as=0 is a request without a user.
func newUserPreferenceFixture(t *testing.T) *userPreferenceFixture {
	t.Helper()
	dbtest.SetupSQLite(t)
	gin.SetMode(gin.TestMode)
	type seeded struct{ user, other *models.User }
	s, err := db.ExecuteTransaction(func(tx *sql.Tx) (seeded, error) {
		user, err := transactional.UserRepository.Create(tx, "ops@example.com", "Ops Engineer", "x")
		if err != nil {
			return seeded{}, err
		}
		other, err := transactional.UserRepository.Create(tx, "dev@example.com", "Dev", "x")
		return seeded{user: user, other: other}, err
	})
	if err != nil {
		t.Fatalf("seed: %v", err)
	}
	f := &userPreferenceFixture{
		sdkConfigFixture: &sdkConfigFixture{t: t, router: gin.New()},
		user:             s.user.Id,
		other:            s.other.Id,
	}
	scope := func(c *gin.Context) {
		userId := f.user
		if raw := c.Query("as"); raw != "" {
			userId, _ = strconv.Atoi(raw)
		}
		if userId != 0 {
			c.Set(middleware.UserIdContextKey, userId)
		}
	}
	api := f.router.Group("/api", scope, middleware.Transactional)
	api.GET("/me/preferences", UserPreferenceController.Get)
	api.PUT("/me/preferences/span-viewer", UserPreferenceController.PutSpanViewer)
	api.PUT("/me/preferences/language", UserPreferenceController.PutLanguage)
	return f
}

func (f *userPreferenceFixture) rows(userId int) int {
	f.t.Helper()
	count, err := db.ExecuteTransaction(func(tx *sql.Tx) (int, error) {
		var n int
		err := tx.QueryRow("SELECT COUNT(*) FROM user_preferences WHERE user_id = ?", userId).Scan(&n)
		return n, err
	})
	if err != nil {
		f.t.Fatalf("count rows: %v", err)
	}
	return count
}

func (f *userPreferenceFixture) store(userId int, value string) {
	f.t.Helper()
	_, err := db.ExecuteTransaction(func(tx *sql.Tx) (struct{}, error) {
		return struct{}{}, transactional.UserPreferenceRepository.Upsert(tx, userId, spanViewerPreferenceKey, value, ruleTimestamp())
	})
	if err != nil {
		f.t.Fatalf("store %q: %v", value, err)
	}
}

func (f *userPreferenceFixture) spanViewer(path string) map[string]any {
	f.t.Helper()
	code, out := f.do("GET", path, "")
	if code != http.StatusOK {
		f.t.Fatalf("GET %s = %d %v", path, code, out)
	}
	spanViewer, ok := out["spanViewer"].(map[string]any)
	if !ok {
		f.t.Fatalf("GET %s = %v, want a spanViewer object", path, out)
	}
	return spanViewer
}

func wantSpanViewer(t *testing.T, what string, got map[string]any, layout string, selfTime, breakdown, parentBox bool) {
	t.Helper()
	want := map[string]any{"layout": layout, "selfTime": selfTime, "breakdown": breakdown, "parentBox": parentBox}
	if len(got) != len(want) {
		t.Errorf("%s = %v, want %v", what, got, want)
		return
	}
	for key, value := range want {
		if got[key] != value {
			t.Errorf("%s = %v, want %v", what, got, want)
			return
		}
	}
}

func TestUserPreferenceSpanViewerRoundTrip(t *testing.T) {
	f := newUserPreferenceFixture(t)

	wantSpanViewer(t, "nothing stored", f.spanViewer("/api/me/preferences"), "tree", false, false, false)
	if n := f.rows(f.user); n != 0 {
		t.Errorf("reading the defaults stored %d rows, want none", n)
	}

	code, saved := f.do("PUT", "/api/me/preferences/span-viewer", `{"layout":"flame","selfTime":true,"breakdown":true,"parentBox":false,"unknown":"dropped"}`)
	if code != http.StatusOK {
		t.Fatalf("put = %d %v", code, saved)
	}
	wantSpanViewer(t, "put response", saved, "flame", true, true, false)
	wantSpanViewer(t, "after the put", f.spanViewer("/api/me/preferences"), "flame", true, true, false)

	code, saved = f.do("PUT", "/api/me/preferences/span-viewer", `{"layout":"tree","parentBox":true}`)
	if code != http.StatusOK {
		t.Fatalf("second put = %d %v", code, saved)
	}
	wantSpanViewer(t, "second put response", saved, "tree", false, false, true)
	wantSpanViewer(t, "after the second put", f.spanViewer("/api/me/preferences"), "tree", false, false, true)
	if n := f.rows(f.user); n != 1 {
		t.Errorf("two puts left %d rows for the user, want 1", n)
	}

	as := "?as=" + strconv.Itoa(f.other)
	wantSpanViewer(t, "another user", f.spanViewer("/api/me/preferences"+as), "tree", false, false, false)
	if code, out := f.do("PUT", "/api/me/preferences/span-viewer"+as, `{"layout":"flame"}`); code != http.StatusOK {
		t.Fatalf("put as another user = %d %v", code, out)
	}
	wantSpanViewer(t, "another user after their put", f.spanViewer("/api/me/preferences"+as), "flame", false, false, false)
	wantSpanViewer(t, "the first user after another user's put", f.spanViewer("/api/me/preferences"), "tree", false, false, true)
}

func TestUserPreferenceSpanViewerRejectsInvalidInput(t *testing.T) {
	f := newUserPreferenceFixture(t)

	for name, body := range map[string]string{
		"unknown layout": `{"layout":"grid","selfTime":true}`,
		"no layout":      `{"selfTime":true}`,
		"other case":     `{"layout":"Flame"}`,
	} {
		code, out := f.do("PUT", "/api/me/preferences/span-viewer", body)
		if code != http.StatusUnprocessableEntity || out["error"] != "layout must be tree or flame" {
			t.Errorf("%s: got %d %v, want 422 layout must be tree or flame", name, code, out)
		}
	}
	for name, body := range map[string]string{
		"not json":          `{"layout":`,
		"string for a bool": `{"layout":"tree","selfTime":"yes"}`,
	} {
		code, out := f.do("PUT", "/api/me/preferences/span-viewer", body)
		if code != http.StatusBadRequest || out["error"] != "Invalid request body" {
			t.Errorf("%s: got %d %v, want 400 Invalid request body", name, code, out)
		}
	}
	if n := f.rows(f.user); n != 0 {
		t.Errorf("rejected puts stored %d rows, want none", n)
	}
	wantSpanViewer(t, "after rejected puts", f.spanViewer("/api/me/preferences"), "tree", false, false, false)
}

func TestUserPreferenceCorruptStoredValueAnswersDefaults(t *testing.T) {
	f := newUserPreferenceFixture(t)

	for name, value := range map[string]string{
		"not json":           `{not json`,
		"unknown layout":     `{"layout":"grid","selfTime":true}`,
		"wrong type":         `{"layout":"flame","selfTime":"yes"}`,
		"not an object":      `"flame"`,
		"empty":              ``,
		"layout of a number": `{"layout":3}`,
	} {
		f.store(f.user, value)
		wantSpanViewer(t, name, f.spanViewer("/api/me/preferences"), "tree", false, false, false)
	}

	if code, out := f.do("PUT", "/api/me/preferences/span-viewer", `{"layout":"flame","breakdown":true}`); code != http.StatusOK {
		t.Fatalf("put over a corrupt value = %d %v", code, out)
	}
	wantSpanViewer(t, "after replacing a corrupt value", f.spanViewer("/api/me/preferences"), "flame", false, true, false)
	if n := f.rows(f.user); n != 1 {
		t.Errorf("rows = %d, want 1", n)
	}
}

func TestUserPreferenceRequiresUser(t *testing.T) {
	f := newUserPreferenceFixture(t)

	if code, out := f.do("GET", "/api/me/preferences?as=0", ""); code != http.StatusUnauthorized {
		t.Errorf("get without a user = %d %v, want 401", code, out)
	}
	if code, out := f.do("PUT", "/api/me/preferences/span-viewer?as=0", `{"layout":"flame"}`); code != http.StatusUnauthorized {
		t.Errorf("put without a user = %d %v, want 401", code, out)
	}
	for _, userId := range []int{f.user, f.other} {
		if n := f.rows(userId); n != 0 {
			t.Errorf("a put without a user stored %d rows for user %d, want none", n, userId)
		}
	}
}

func (f *userPreferenceFixture) locale(path string) any {
	f.t.Helper()
	code, out := f.do("GET", path, "")
	if code != http.StatusOK {
		f.t.Fatalf("GET %s = %d %v", path, code, out)
	}
	language, ok := out["language"].(map[string]any)
	if !ok {
		f.t.Fatalf("GET %s = %v, want a language object", path, out)
	}
	return language["locale"]
}

func TestUserPreferenceLanguageRoundTrip(t *testing.T) {
	f := newUserPreferenceFixture(t)

	if got := f.locale("/api/me/preferences"); got != "" {
		t.Errorf("nothing stored: locale = %v, want the browser default", got)
	}
	for _, locale := range []string{"zh-CN", "en", ""} {
		code, saved := f.do("PUT", "/api/me/preferences/language", `{"locale":"`+locale+`"}`)
		if code != http.StatusOK || saved["locale"] != locale {
			t.Fatalf("put %q = %d %v", locale, code, saved)
		}
		if got := f.locale("/api/me/preferences"); got != locale {
			t.Errorf("after putting %q: locale = %v", locale, got)
		}
	}
	if n := f.rows(f.user); n != 1 {
		t.Errorf("puts left %d rows for the user, want 1", n)
	}

	if code, out := f.do("PUT", "/api/me/preferences/span-viewer", `{"layout":"flame"}`); code != http.StatusOK {
		t.Fatalf("span viewer put = %d %v", code, out)
	}
	if code, out := f.do("PUT", "/api/me/preferences/language", `{"locale":"zh-CN"}`); code != http.StatusOK {
		t.Fatalf("language put = %d %v", code, out)
	}
	wantSpanViewer(t, "span viewer beside a language", f.spanViewer("/api/me/preferences"), "flame", false, false, false)
	if got := f.locale("/api/me/preferences?as=" + strconv.Itoa(f.other)); got != "" {
		t.Errorf("another user: locale = %v, want the browser default", got)
	}
}

func TestUserPreferenceLanguageRejectsInvalidInput(t *testing.T) {
	f := newUserPreferenceFixture(t)

	for name, body := range map[string]string{
		"unknown locale": `{"locale":"fr"}`,
		"other case":     `{"locale":"zh-cn"}`,
	} {
		if code, out := f.do("PUT", "/api/me/preferences/language", body); code != http.StatusUnprocessableEntity {
			t.Errorf("%s: got %d %v, want 422", name, code, out)
		}
	}
	if code, out := f.do("PUT", "/api/me/preferences/language", `{"locale":3}`); code != http.StatusBadRequest {
		t.Errorf("number for a locale: got %d %v, want 400", code, out)
	}
	if n := f.rows(f.user); n != 0 {
		t.Errorf("rejected puts stored %d rows, want none", n)
	}
}

func TestUserPreferenceLanguageCorruptStoredValueAnswersBrowserDefault(t *testing.T) {
	f := newUserPreferenceFixture(t)

	for name, value := range map[string]string{
		"not json":       `{not json`,
		"unknown locale": `{"locale":"fr"}`,
		"not an object":  `"zh-CN"`,
	} {
		_, err := db.ExecuteTransaction(func(tx *sql.Tx) (struct{}, error) {
			return struct{}{}, transactional.UserPreferenceRepository.Upsert(tx, f.user, languagePreferenceKey, value, ruleTimestamp())
		})
		if err != nil {
			t.Fatalf("store %q: %v", value, err)
		}
		if got := f.locale("/api/me/preferences"); got != "" {
			t.Errorf("%s: locale = %v, want the browser default", name, got)
		}
	}
}
