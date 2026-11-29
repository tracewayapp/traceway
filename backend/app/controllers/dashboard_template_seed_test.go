//go:build !telemetry_ch && !transactional_pg && !telemetry_duckdb

package controllers

import (
	"database/sql"
	"encoding/json"
	"net/http"
	"strings"
	"testing"

	"github.com/google/uuid"
	"github.com/tracewayapp/lit/v2"
	"github.com/tracewayapp/traceway/backend/v2/app/clientmetrics"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"
	"github.com/tracewayapp/traceway/backend/v2/app/migrations"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
	dashboardsvc "github.com/tracewayapp/traceway/backend/v2/app/services/dashboards"
	_ "modernc.org/sqlite"
)

func TestSeededDashboardTemplatesAreValid(t *testing.T) {
	mainDB, err := sql.Open("sqlite", ":memory:")
	if err != nil {
		t.Fatalf("open main sqlite: %v", err)
	}
	mainDB.SetMaxOpenConns(1)

	telemetryDB, err := sql.Open("sqlite", ":memory:")
	if err != nil {
		t.Fatalf("open telemetry sqlite: %v", err)
	}
	telemetryDB.SetMaxOpenConns(1)

	prevDB, prevTelemetry, prevDriver := db.DB, db.TelemetryDB, db.Driver
	db.DB = mainDB
	db.TelemetryDB = telemetryDB
	db.Driver = lit.SQLite
	models.Init(db.Driver)
	t.Cleanup(func() {
		mainDB.Close()
		telemetryDB.Close()
		db.DB = prevDB
		db.TelemetryDB = prevTelemetry
		db.Driver = prevDriver
	})

	if err := migrations.Run("sqlite"); err != nil {
		t.Fatalf("run migrations: %v", err)
	}

	tx, err := mainDB.Begin()
	if err != nil {
		t.Fatalf("begin: %v", err)
	}
	defer tx.Rollback()

	templates, err := transactional.DashboardTemplateRepository.FindAll(tx)
	if err != nil {
		t.Fatalf("list templates: %v", err)
	}

	expectedKeys := []string{
		"traceway-clickhouse", "traceway-duckdb",
		"golang", "traceway-otel-agent", "browser-performance", "mobile-performance", "flutter-performance",
		"react-native-performance",
	}
	byKey := map[string]*models.DashboardTemplate{}
	for _, tpl := range templates {
		byKey[tpl.Key] = tpl
	}
	for _, key := range expectedKeys {
		if byKey[key] == nil {
			t.Errorf("template %s is not seeded", key)
		}
	}

	for _, tpl := range templates {
		def, err := dashboardsvc.ParseDefinition(tpl.Definition)
		if err != nil {
			t.Errorf("template %s definition does not parse: %v", tpl.Key, err)
			continue
		}
		if len(def.Widgets) == 0 {
			t.Errorf("template %s has no widgets", tpl.Key)
		}
		if msg := validateDefinitionWidgets(def); msg != "" {
			t.Errorf("template %s definition invalid: %s", tpl.Key, msg)
		}
	}

	if keys := defaultTemplateKeysForFramework("react"); len(keys) != 1 || keys[0] != "browser-performance" {
		t.Errorf("a browser project starts with the Web Performance dashboard, got %v", keys)
	}
	for _, framework := range []string{"ios", "android"} {
		if keys := defaultTemplateKeysForFramework(framework); len(keys) != 1 || keys[0] != "mobile-performance" {
			t.Errorf("a %s project starts with the Mobile Performance dashboard, got %v", framework, keys)
		}
	}
	if keys := defaultTemplateKeysForFramework("react-native"); len(keys) != 1 || keys[0] != "react-native-performance" {
		t.Errorf("a react-native project starts with the React Native Performance dashboard, got %v", keys)
	}
	if keys := defaultTemplateKeysForFramework("flutter"); len(keys) != 1 || keys[0] != "flutter-performance" {
		t.Errorf("a flutter project starts with the Flutter Performance dashboard, got %v", keys)
	}

	for _, framework := range []string{"opentelemetry", "react", "gin", "flutter", "react-native", "ios", ""} {
		for _, key := range defaultTemplateKeysForFramework(framework) {
			if byKey[key] == nil {
				t.Errorf("default template %s for framework %q is not seeded", key, framework)
			}
		}
	}

	if flutter := byKey["flutter-performance"]; flutter != nil {
		if flutter.Name != "Flutter Performance" || flutter.Category != "mobile" {
			t.Errorf("flutter template is %q in %q", flutter.Name, flutter.Category)
		}
		assertClientMetricTemplate(t, flutter)
	}

	if reactNative := byKey["react-native-performance"]; reactNative != nil {
		if reactNative.Name != "React Native Performance" || reactNative.Category != "mobile" {
			t.Errorf("react-native template is %q in %q", reactNative.Name, reactNative.Category)
		}
		assertClientMetricTemplate(t, reactNative)
		def, _ := dashboardsvc.ParseDefinition(reactNative.Definition)
		titles := make([]string, 0, len(def.Widgets))
		for _, w := range def.Widgets {
			titles = append(titles, w.Title)
		}
		want := []string{
			"Sessions", "Sessions by OS", "Users", "Users Affected", "Crashes", "Crashes by Release",
			"Request Duration", "Request Duration by Release", "Request Duration by OS", "Request Duration by Host",
			"Request Duration by Country", "Failed Requests",
		}
		if strings.Join(titles, "|") != strings.Join(want, "|") {
			t.Errorf("react-native-performance has the tiles %v, want %v", titles, want)
		}
	}

	// The Android and iOS SDKs count ANRs (and watchdog kills) as app.anr and out-of-memory kills as
	// app.oom; the Mobile Performance dashboard charts them as the counters they are.
	if mobile := byKey["mobile-performance"]; mobile != nil {
		assertClientMetricTemplate(t, mobile)
		charted := map[string]string{}
		def, _ := dashboardsvc.ParseDefinition(mobile.Definition)
		for _, w := range def.Widgets {
			var cfg struct {
				Sources []struct{ Name, Aggregation string } `json:"sources"`
			}
			_ = json.Unmarshal(w.Config, &cfg)
			for _, src := range cfg.Sources {
				charted[src.Name] = src.Aggregation
			}
		}
		for _, name := range []string{"app.anr", "app.oom", "app.hang", "app.crash"} {
			if charted[name] != "sum" {
				t.Errorf("mobile-performance charts %s as %q, want a sum", name, charted[name])
			}
		}
	}
}

// clientMetricCommonDimensions are kept on every client metric whatever its catalog
// entry lists: the release and the operating system from the resource, the country
// from the request and the screen from the data point.
var clientMetricCommonDimensions = map[string]bool{"service.version": true, "os.name": true, clientmetrics.DimensionCountry: true, "screen": true}

// reactNativeMetrics are the catalog metrics @tracewayapp/react-native sends.
var reactNativeMetrics = map[string]bool{
	"app.session": true, "app.crash": true, "app.user": true, "app.user.affected": true,
	"app.request.duration": true, "app.request.bytes": true, "app.request.failed": true, "app.request.failed.total": true,
}

// assertClientMetricTemplate checks that every chart of a client template reads a
// catalog metric with an aggregation the metric query accepts for its shape, grouped
// by a dimension the pipeline keeps. A name outside the catalog would chart nothing.
func assertClientMetricTemplate(t *testing.T, tpl *models.DashboardTemplate) {
	t.Helper()
	def, err := dashboardsvc.ParseDefinition(tpl.Definition)
	if err != nil {
		t.Fatalf("template %s definition does not parse: %v", tpl.Key, err)
	}
	for _, w := range def.Widgets {
		if w.WidgetType != "line_chart" && w.WidgetType != "breakdown_table" {
			t.Errorf("%s: widget %q is a %s", tpl.Key, w.Title, w.WidgetType)
		}
		var cfg struct {
			Sources []struct {
				Type        string `json:"type"`
				Name        string `json:"name"`
				Aggregation string `json:"aggregation"`
				GroupBy     string `json:"groupBy"`
				Label       string `json:"label"`
			} `json:"sources"`
		}
		if err := json.Unmarshal(w.Config, &cfg); err != nil {
			t.Errorf("%s: widget %q config: %v", tpl.Key, w.Title, err)
			continue
		}
		if len(cfg.Sources) == 0 {
			t.Errorf("%s: widget %q has no sources", tpl.Key, w.Title)
		}
		for _, src := range cfg.Sources {
			metric, ok := clientmetrics.Lookup(src.Name)
			if !ok {
				t.Errorf("%s: widget %q charts %s, which is not in the client metric catalog", tpl.Key, w.Title, src.Name)
				continue
			}
			if src.Type != "metric" || src.Label == "" {
				t.Errorf("%s: widget %q source %s is %q labelled %q", tpl.Key, w.Title, src.Name, src.Type, src.Label)
			}
			isPercentile := src.Aggregation == "p75" || src.Aggregation == "p95"
			if metric.Shape == clientmetrics.Counter && src.Aggregation != "sum" || metric.Shape == clientmetrics.Distribution && !isPercentile {
				t.Errorf("%s: widget %q aggregates %s with %s", tpl.Key, w.Title, src.Name, src.Aggregation)
			}
			if _, listed := metric.Dims[src.GroupBy]; src.GroupBy != "" && !listed && !clientMetricCommonDimensions[src.GroupBy] {
				t.Errorf("%s: widget %q groups %s by %s, a dimension it does not carry", tpl.Key, w.Title, src.Name, src.GroupBy)
			}
			// The React Native SDK starts none of the native SDKs' clients, which measure everything else.
			if tpl.Key == "react-native-performance" && !reactNativeMetrics[src.Name] {
				t.Errorf("%s: widget %q charts %s, which the React Native SDK never sends", tpl.Key, w.Title, src.Name)
			}
			// The Flutter SDK has no native code to see an ANR or an out-of-memory kill.
			if tpl.Key == "flutter-performance" && (src.Name == "app.anr" || src.Name == "app.oom") {
				t.Errorf("%s: widget %q charts %s, which the Flutter SDK never sends", tpl.Key, w.Title, src.Name)
			}
		}
	}
}

// assertFlutterPerformanceDashboard checks that a new Flutter project starts with
// exactly the Flutter Performance dashboard.
func assertFlutterPerformanceDashboard(t *testing.T, tx *sql.Tx, projectId uuid.UUID) {
	t.Helper()
	assignments, err := transactional.DashboardRepository.FindAssignmentsByProject(tx, projectId)
	if err != nil {
		t.Fatalf("list assignments: %v", err)
	}
	if len(assignments) != 1 {
		t.Fatalf("a new flutter project has %d dashboards, want 1", len(assignments))
	}
	dashboard, err := transactional.DashboardRepository.FindById(tx, assignments[0].DashboardId)
	if err != nil || dashboard == nil {
		t.Fatalf("load dashboard: (%v, %v)", dashboard, err)
	}
	if dashboard.TemplateKey == nil || *dashboard.TemplateKey != "flutter-performance" || dashboard.Name != "Flutter Performance" {
		t.Errorf("a new flutter project starts with %q (template %v), want Flutter Performance", dashboard.Name, dashboard.TemplateKey)
	}
}

func createdProjectId(t *testing.T, body []byte, path ...string) uuid.UUID {
	t.Helper()
	var payload map[string]any
	if err := json.Unmarshal(body, &payload); err != nil {
		t.Fatalf("decode response %q: %v", body, err)
	}
	for _, key := range path {
		payload, _ = payload[key].(map[string]any)
	}
	idStr, _ := payload["id"].(string)
	id, err := uuid.Parse(idStr)
	if err != nil {
		t.Fatalf("response %s has no project id: %v", body, err)
	}
	return id
}

// Every way a project is created installs its framework's default dashboards.
func TestNewFlutterProjectStartsWithFlutterPerformanceDashboard(t *testing.T) {
	const flutterProject = `"projectName":"Shop App","framework":"flutter"`

	t.Run("batch", func(t *testing.T) {
		setupSetupControllerDB(t)
		tx, err := db.DB.Begin()
		if err != nil {
			t.Fatalf("begin: %v", err)
		}
		defer tx.Rollback()
		userId, orgId := createSetupTestAccount(t, tx, "batch@example.com", "owner")

		results, err := batchCreateProjects(tx, orgId, userId, []BatchProjectInput{{Name: "Shop App", Framework: "flutter"}})
		if err != nil {
			t.Fatalf("batch create: %v", err)
		}
		assertFlutterPerformanceDashboard(t, tx, results[0].Project.Id)
	})

	t.Run("project page", func(t *testing.T) {
		setupSetupControllerDB(t)
		tx, err := db.DB.Begin()
		if err != nil {
			t.Fatalf("begin: %v", err)
		}
		userId, orgId := createSetupTestAccount(t, tx, "ui@example.com", "owner")
		current, err := transactional.ProjectRepository.CreateWithOrganization(tx, "Backend", "custom", orgId)
		if err != nil {
			t.Fatalf("create current project: %v", err)
		}
		if err := tx.Commit(); err != nil {
			t.Fatalf("commit: %v", err)
		}

		// CreateProject runs its own transaction.
		c, recorder := newControllerTestContext(t, nil, userId, http.MethodPost, "/api/projects", `{"name":"Shop App","framework":"flutter"}`)
		c.Set(middleware.ProjectIdContextKey, current.Id)
		ProjectController.CreateProject(c)
		if recorder.Code != http.StatusCreated {
			t.Fatalf("create project: status = %d, body = %s", recorder.Code, recorder.Body.String())
		}
		projectId := createdProjectId(t, recorder.Body.Bytes())

		tx, err = db.DB.Begin()
		if err != nil {
			t.Fatalf("begin: %v", err)
		}
		defer tx.Rollback()
		assertFlutterPerformanceDashboard(t, tx, projectId)

	})

	t.Run("registration", func(t *testing.T) {
		setupSetupControllerDB(t)
		initRegistrationJWT(t)
		tx, err := db.DB.Begin()
		if err != nil {
			t.Fatalf("begin: %v", err)
		}
		defer tx.Rollback()

		c, recorder := newControllerTestContext(t, tx, 0, http.MethodPost, "/api/register",
			`{"email":"new@example.com","name":"A","password":"password1","organizationName":"Shop","timezone":"UTC",`+flutterProject+`}`)
		AuthController.Register(c)
		if recorder.Code != http.StatusCreated {
			t.Fatalf("register: status = %d, body = %s", recorder.Code, recorder.Body.String())
		}
		assertFlutterPerformanceDashboard(t, tx, createdProjectId(t, recorder.Body.Bytes(), "project"))
	})

	t.Run("oauth signup", func(t *testing.T) {
		setupSetupControllerDB(t)
		initRegistrationJWT(t)
		tx, err := db.DB.Begin()
		if err != nil {
			t.Fatalf("begin: %v", err)
		}
		defer tx.Rollback()
		user, err := transactional.UserRepository.Create(tx, "oauth@example.com", "OAuth User", "hashed-password")
		if err != nil {
			t.Fatalf("create user: %v", err)
		}

		c, recorder := newControllerTestContext(t, tx, user.Id, http.MethodPost, "/api/oauth/setup",
			`{"organizationName":"Shop","timezone":"UTC",`+flutterProject+`}`)
		OAuthController.FinishSetup(c)
		if recorder.Code != http.StatusCreated {
			t.Fatalf("finish setup: status = %d, body = %s", recorder.Code, recorder.Body.String())
		}
		assertFlutterPerformanceDashboard(t, tx, createdProjectId(t, recorder.Body.Bytes(), "project"))
	})
}

// assertReactNativePerformanceDashboard checks that a React Native project has exactly the React Native
// Performance dashboard.
func assertReactNativePerformanceDashboard(t *testing.T, tx *sql.Tx, projectId uuid.UUID) {
	t.Helper()
	assignments, err := transactional.DashboardRepository.FindAssignmentsByProject(tx, projectId)
	if err != nil {
		t.Fatalf("list assignments: %v", err)
	}
	if len(assignments) != 1 {
		t.Fatalf("a react-native project has %d dashboards, want 1", len(assignments))
	}
	dashboard, err := transactional.DashboardRepository.FindById(tx, assignments[0].DashboardId)
	if err != nil || dashboard == nil {
		t.Fatalf("load dashboard: (%v, %v)", dashboard, err)
	}
	if dashboard.TemplateKey == nil || *dashboard.TemplateKey != "react-native-performance" || dashboard.Name != "React Native Performance" {
		t.Errorf("a react-native project has %q (template %v), want React Native Performance", dashboard.Name, dashboard.TemplateKey)
	}
}

// A React Native project gets its default dashboard on every path an Android or iOS project gets Mobile Performance.
func TestReactNativeProjectGetsReactNativePerformanceDashboard(t *testing.T) {
	t.Run("batch", func(t *testing.T) {
		setupSetupControllerDB(t)
		tx, err := db.DB.Begin()
		if err != nil {
			t.Fatalf("begin: %v", err)
		}
		defer tx.Rollback()
		userId, orgId := createSetupTestAccount(t, tx, "rn-batch@example.com", "owner")

		results, err := batchCreateProjects(tx, orgId, userId, []BatchProjectInput{{Name: "RN App", Framework: "react-native"}})
		if err != nil {
			t.Fatalf("batch create: %v", err)
		}
		assertReactNativePerformanceDashboard(t, tx, results[0].Project.Id)
	})

	t.Run("project page", func(t *testing.T) {
		setupSetupControllerDB(t)
		tx, err := db.DB.Begin()
		if err != nil {
			t.Fatalf("begin: %v", err)
		}
		userId, orgId := createSetupTestAccount(t, tx, "rn@example.com", "owner")
		current, err := transactional.ProjectRepository.CreateWithOrganization(tx, "Backend", "custom", orgId)
		if err != nil {
			t.Fatalf("create current project: %v", err)
		}
		if err := tx.Commit(); err != nil {
			t.Fatalf("commit: %v", err)
		}
		c, recorder := newControllerTestContext(t, nil, userId, http.MethodPost, "/api/projects", `{"name":"RN App","framework":"react-native"}`)
		c.Set(middleware.ProjectIdContextKey, current.Id)
		ProjectController.CreateProject(c)
		if recorder.Code != http.StatusCreated {
			t.Fatalf("create project: status = %d, body = %s", recorder.Code, recorder.Body.String())
		}
		projectId := createdProjectId(t, recorder.Body.Bytes())
		tx, err = db.DB.Begin()
		if err != nil {
			t.Fatalf("begin: %v", err)
		}
		defer tx.Rollback()
		assertReactNativePerformanceDashboard(t, tx, projectId)
	})

	// A project that was created before the template existed has no dashboard; the Dashboards page offers it.
	t.Run("populate defaults", func(t *testing.T) {
		setupSetupControllerDB(t)
		tx, err := db.DB.Begin()
		if err != nil {
			t.Fatalf("begin: %v", err)
		}
		defer tx.Rollback()
		userId, orgId := createSetupTestAccount(t, tx, "rn-existing@example.com", "owner")
		project, err := transactional.ProjectRepository.CreateWithOrganization(tx, "RN App", "react-native", orgId)
		if err != nil {
			t.Fatalf("create project: %v", err)
		}
		if assignments, err := transactional.DashboardRepository.FindAssignmentsByProject(tx, project.Id); err != nil || len(assignments) != 0 {
			t.Fatalf("a project created by the repository alone has %d dashboards (%v), want none", len(assignments), err)
		}

		list, listed := newControllerTestContext(t, tx, userId, http.MethodGet, "/api/dashboards", "")
		list.Set(middleware.ProjectIdContextKey, project.Id)
		DashboardsController.List(list)
		if listed.Code != http.StatusOK || !strings.Contains(listed.Body.String(), `"canPopulateDefaults":true`) {
			t.Fatalf("list: status = %d, body = %s, want canPopulateDefaults", listed.Code, listed.Body.String())
		}

		c, recorder := newControllerTestContext(t, tx, userId, http.MethodPost, "/api/dashboards/populate-defaults", "{}")
		c.Set(middleware.ProjectIdContextKey, project.Id)
		DashboardsController.PopulateDefaults(c)
		if recorder.Code != http.StatusCreated {
			t.Fatalf("populate defaults: status = %d, body = %s", recorder.Code, recorder.Body.String())
		}
		assertReactNativePerformanceDashboard(t, tx, project.Id)
	})
}

// A second project on the same template names its copy after itself instead of "Mobile Performance 2".
func TestSecondProjectDefaultDashboardIsNamedAfterTheProject(t *testing.T) {
	setupSetupControllerDB(t)
	tx, err := db.DB.Begin()
	if err != nil {
		t.Fatalf("begin: %v", err)
	}
	defer tx.Rollback()
	userId, orgId := createSetupTestAccount(t, tx, "names@example.com", "owner")

	results, err := batchCreateProjects(tx, orgId, userId, []BatchProjectInput{
		{Name: "Android App", Framework: "android"},
		{Name: "iOS App", Framework: "ios"},
	})
	if err != nil {
		t.Fatalf("batch create: %v", err)
	}
	for i, want := range []string{"Mobile Performance", "Mobile Performance · iOS App"} {
		assignments, err := transactional.DashboardRepository.FindAssignmentsByProject(tx, results[i].Project.Id)
		if err != nil || len(assignments) != 1 {
			t.Fatalf("%s assignments: %d, %v", results[i].Project.Name, len(assignments), err)
		}
		dashboard, err := transactional.DashboardRepository.FindById(tx, assignments[0].DashboardId)
		if err != nil || dashboard == nil {
			t.Fatalf("load dashboard: (%v, %v)", dashboard, err)
		}
		if dashboard.Name != want {
			t.Errorf("%s got the dashboard %q, want %q", results[i].Project.Name, dashboard.Name, want)
		}
	}
}
