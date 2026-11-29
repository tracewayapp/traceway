//go:build !transactional_pg && !telemetry_ch && !telemetry_duckdb

package opampcontrollers

import (
	"bytes"
	"compress/gzip"
	"context"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/google/uuid"
	"github.com/open-telemetry/opamp-go/client"
	"github.com/open-telemetry/opamp-go/client/types"
	"github.com/open-telemetry/opamp-go/protobufs"
	"github.com/tracewayapp/traceway/backend/v2/app/cache"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/dbtest"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
	"github.com/tracewayapp/traceway/backend/v2/app/sdkconfig"
	"google.golang.org/protobuf/proto"
)

const opampPath = "/api/otel/v1/opamp"

type opampFixture struct {
	t       *testing.T
	router  *gin.Engine
	project *models.Project
}

func newOpampFixture(t *testing.T) *opampFixture {
	t.Helper()
	dbtest.SetupSQLite(t)
	gin.SetMode(gin.TestMode)
	cache.SdkConfigCache.InvalidateAll()
	t.Cleanup(cache.SdkConfigCache.InvalidateAll)
	project, err := db.ExecuteTransaction(func(tx *sql.Tx) (*models.Project, error) {
		org, err := transactional.OrganizationRepository.Create(tx, "opamp-org", "UTC")
		if err != nil {
			return nil, err
		}
		return transactional.ProjectRepository.CreateWithOrganization(tx, "web", "react", org.Id)
	})
	if err != nil {
		t.Fatalf("seed project: %v", err)
	}
	f := &opampFixture{t: t, router: gin.New(), project: project}
	f.router.POST(opampPath, func(c *gin.Context) {
		c.Set(middleware.ProjectIdContextKey, project.Id)
		c.Set(middleware.ProjectContextKey, project)
	}, OpampController.Poll)
	return f
}

func (f *opampFixture) rule(name, conditions, settings string) int {
	f.t.Helper()
	now := time.Now().UTC()
	id, err := db.ExecuteTransaction(func(tx *sql.Tx) (int, error) {
		rules, err := transactional.SdkConfigRepository.ListRules(tx, f.project.Id)
		if err != nil {
			return 0, err
		}
		return transactional.SdkConfigRepository.CreateRule(tx, &models.SdkConfigRule{
			ProjectId: f.project.Id, Name: name, Position: len(rules), Enabled: true,
			Conditions: models.JSONText(conditions), Settings: models.JSONText(settings), CreatedAt: now, UpdatedAt: now,
		})
	})
	if err != nil {
		f.t.Fatalf("create rule: %v", err)
	}
	cache.SdkConfigCache.Invalidate(f.project.Id)
	return id
}

func (f *opampFixture) post(body []byte, headers map[string]string) *httptest.ResponseRecorder {
	f.t.Helper()
	recorder := httptest.NewRecorder()
	req := httptest.NewRequest(http.MethodPost, opampPath, bytes.NewReader(body))
	req.Header.Set("Content-Type", contentType)
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	f.router.ServeHTTP(recorder, req)
	return recorder
}

func (f *opampFixture) poll(msg *protobufs.AgentToServer) *protobufs.ServerToAgent {
	f.t.Helper()
	body, err := proto.Marshal(msg)
	if err != nil {
		f.t.Fatal(err)
	}
	recorder := f.post(body, nil)
	if recorder.Code != http.StatusOK {
		f.t.Fatalf("poll = %d %s", recorder.Code, recorder.Body.String())
	}
	var resp protobufs.ServerToAgent
	if err := proto.Unmarshal(recorder.Body.Bytes(), &resp); err != nil {
		f.t.Fatal(err)
	}
	return &resp
}

func stringKV(key, value string) *protobufs.KeyValue {
	return &protobufs.KeyValue{Key: key, Value: &protobufs.AnyValue{Value: &protobufs.AnyValue_StringValue{StringValue: value}}}
}

func browserDescription(version string) *protobufs.AgentDescription {
	return &protobufs.AgentDescription{
		IdentifyingAttributes:    []*protobufs.KeyValue{stringKV("service.name", "shop-web")},
		NonIdentifyingAttributes: []*protobufs.KeyValue{stringKV("service.version", version), stringKV("browser.name", "Chrome")},
	}
}

const sdkCapabilities = uint64(protobufs.AgentCapabilities_AgentCapabilities_ReportsStatus |
	protobufs.AgentCapabilities_AgentCapabilities_AcceptsRemoteConfig |
	protobufs.AgentCapabilities_AgentCapabilities_ReportsRemoteConfig |
	protobufs.AgentCapabilities_AgentCapabilities_ReportsHeartbeat)

func remoteDocument(t *testing.T, resp *protobufs.ServerToAgent) map[string]any {
	t.Helper()
	object := resp.GetRemoteConfig().GetConfig().GetConfigMap()[ConfigMapKey]
	if object == nil || object.ContentType != "application/json" {
		t.Fatalf("no traceway config in %v", resp)
	}
	var doc map[string]any
	if err := json.Unmarshal(object.Body, &doc); err != nil {
		t.Fatal(err)
	}
	return doc
}

func TestPollDeliversMatchingRulesOnceAndHeartbeat(t *testing.T) {
	f := newOpampFixture(t)
	f.rule("Stream replay for 2.x", `{"all":[{"key":"service.version","op":"version","value":">=2"}]}`, `{"replay":{"mode":"stream"}}`)
	uid := uuid.Must(uuid.NewV7())

	first := f.poll(&protobufs.AgentToServer{InstanceUid: uid[:], Capabilities: sdkCapabilities, AgentDescription: browserDescription("2.3.1")})
	doc := remoteDocument(t, first)
	if doc["replay"].(map[string]any)["mode"] != "stream" {
		t.Fatalf("rule not applied: %v", doc)
	}
	if first.GetConnectionSettings().GetOpamp().GetHeartbeatIntervalSeconds() != 300 {
		t.Errorf("heartbeat = %d, want the default 300", first.GetConnectionSettings().GetOpamp().GetHeartbeatIntervalSeconds())
	}
	if !bytes.Equal(first.InstanceUid, uid[:]) || first.Capabilities&uint64(protobufs.ServerCapabilities_ServerCapabilities_OffersRemoteConfig) == 0 {
		t.Errorf("unexpected envelope: %v", first)
	}

	applied := f.poll(&protobufs.AgentToServer{
		InstanceUid: uid[:], Capabilities: sdkCapabilities, AgentDescription: browserDescription("2.3.1"),
		RemoteConfigStatus: &protobufs.RemoteConfigStatus{LastRemoteConfigHash: first.RemoteConfig.ConfigHash, Status: protobufs.RemoteConfigStatuses_RemoteConfigStatuses_APPLIED},
	})
	if applied.RemoteConfig != nil {
		t.Errorf("config resent although the client has its hash")
	}

	old := f.poll(&protobufs.AgentToServer{
		InstanceUid: uid[:], Capabilities: sdkCapabilities, AgentDescription: browserDescription("1.9.0"),
		RemoteConfigStatus: &protobufs.RemoteConfigStatus{LastRemoteConfigHash: first.RemoteConfig.ConfigHash},
	})
	if doc := remoteDocument(t, old); len(doc) != 1 || doc["schemaVersion"].(float64) != 1 {
		t.Errorf("a client the rule does not match gets the empty overlay, got %v", doc)
	}
}

func TestPollComparesStoredNumericStringsAsNumbers(t *testing.T) {
	f := newOpampFixture(t)
	f.rule("Wide screens", `{"all":[{"key":"screen.width","op":"gte","value":"1200"}]}`, `{"replay":{"mode":"stream"}}`)
	poll := func(width string) map[string]any {
		description := browserDescription("2.0.0")
		description.NonIdentifyingAttributes = append(description.NonIdentifyingAttributes, stringKV("screen.width", width))
		uid := uuid.Must(uuid.NewV7())
		return remoteDocument(t, f.poll(&protobufs.AgentToServer{InstanceUid: uid[:], Capabilities: sdkCapabilities, AgentDescription: description}))
	}
	if doc := poll("1440"); doc["replay"] == nil {
		t.Fatalf("a rule stored with a numeric string did not match a wider screen: %v", doc)
	}
	if doc := poll("800"); doc["replay"] != nil {
		t.Fatalf("a rule stored with a numeric string matched a narrower screen: %v", doc)
	}
}

func TestPollWithoutDescriptionAsksForFullState(t *testing.T) {
	f := newOpampFixture(t)
	uid := uuid.Must(uuid.NewV7())
	resp := f.poll(&protobufs.AgentToServer{InstanceUid: uid[:], Capabilities: sdkCapabilities})
	if resp.Flags&uint64(protobufs.ServerToAgentFlags_ServerToAgentFlags_ReportFullState) == 0 || resp.RemoteConfig != nil {
		t.Fatalf("expected a ReportFullState request, got %v", resp)
	}

	assigned := f.poll(&protobufs.AgentToServer{InstanceUid: uid[:], Flags: uint64(protobufs.AgentToServerFlags_AgentToServerFlags_RequestInstanceUid)})
	if len(assigned.GetAgentIdentification().GetNewInstanceUid()) != 16 {
		t.Fatalf("no new instance uid: %v", assigned)
	}
}

func TestPollGivesCapturedClientsAShortHeartbeat(t *testing.T) {
	f := newOpampFixture(t)
	uid := uuid.Must(uuid.NewV7())
	now := time.Now().UTC()
	_, err := db.ExecuteTransaction(func(tx *sql.Tx) (struct{}, error) {
		return struct{}{}, transactional.SdkConfigRepository.CreateCapture(tx, &models.SdkCapture{
			Id: uuid.Must(uuid.NewV7()), ProjectId: f.project.Id, Label: "device",
			Conditions: models.JSONText(`{"all":[{"key":"service.instance.id","op":"eq","value":"` + uid.String() + `"}]}`),
			Actions:    models.JSONText(`{"lookbackSeconds":600,"signals":["*"],"replay":true}`),
			ExpiresAt:  now.Add(time.Hour), CreatedAt: now,
		})
	})
	if err != nil {
		t.Fatal(err)
	}
	description := browserDescription("2.0.0")
	description.IdentifyingAttributes = append(description.IdentifyingAttributes, stringKV("service.instance.id", uid.String()))
	resp := f.poll(&protobufs.AgentToServer{InstanceUid: uid[:], Capabilities: sdkCapabilities, AgentDescription: description})
	captures := remoteDocument(t, resp)["captures"].([]any)
	if len(captures) != 1 || resp.ConnectionSettings.Opamp.HeartbeatIntervalSeconds != sdkconfig.CaptureHeartbeatSeconds {
		t.Fatalf("captured client got %v with heartbeat %d", captures, resp.ConnectionSettings.Opamp.HeartbeatIntervalSeconds)
	}
	readProgress := func() *models.SdkCapture {
		rows, err := db.ExecuteTransaction(func(tx *sql.Tx) ([]*models.SdkCapture, error) {
			return transactional.SdkConfigRepository.ListCaptures(tx, f.project.Id, 10)
		})
		if err != nil || len(rows) != 1 {
			t.Fatalf("progress: %v %v", rows, err)
		}
		return rows[0]
	}
	// Progress is written in the background after the poll is answered.
	waitForProgress := func(reached func(*models.SdkCapture) bool) *models.SdkCapture {
		deadline := time.Now().Add(5 * time.Second)
		for {
			row := readProgress()
			if reached(row) || time.Now().After(deadline) {
				return row
			}
			time.Sleep(10 * time.Millisecond)
		}
	}
	if row := waitForProgress(func(r *models.SdkCapture) bool { return r.DeliveredAt != nil }); row.DeliveredAt == nil || row.AppliedAt != nil {
		t.Fatalf("delivery acknowledged too early: %+v", row)
	}
	f.poll(&protobufs.AgentToServer{InstanceUid: uid[:], Capabilities: sdkCapabilities, AgentDescription: description,
		RemoteConfigStatus: &protobufs.RemoteConfigStatus{LastRemoteConfigHash: resp.RemoteConfig.ConfigHash, Status: protobufs.RemoteConfigStatuses_RemoteConfigStatuses_APPLIED}})
	if row := waitForProgress(func(r *models.SdkCapture) bool { return r.AppliedAt != nil }); row.AppliedAt == nil || row.ReceivedAt != nil {
		t.Fatalf("incorrect applied state: %+v", row)
	}
}

func TestPollRejectsMalformedRequests(t *testing.T) {
	f := newOpampFixture(t)
	uid := uuid.Must(uuid.NewV7())
	valid, _ := proto.Marshal(&protobufs.AgentToServer{InstanceUid: uid[:], AgentDescription: browserDescription("1.0.0")})

	if got := f.post([]byte("not protobuf at all \xff\xff"), nil); got.Code != http.StatusBadRequest {
		t.Errorf("garbage = %d, want 400", got.Code)
	}
	short, _ := proto.Marshal(&protobufs.AgentToServer{InstanceUid: []byte{1, 2, 3}})
	if got := f.post(short, nil); got.Code != http.StatusBadRequest {
		t.Errorf("short uid = %d, want 400", got.Code)
	}
	if got := f.post(valid, map[string]string{instanceUidHeader: uuid.New().String()}); got.Code != http.StatusBadRequest {
		t.Errorf("mismatched header = %d, want 400", got.Code)
	}
	if got := f.post(valid, map[string]string{instanceUidHeader: uid.String()}); got.Code != http.StatusOK {
		t.Errorf("matching header = %d, want 200", got.Code)
	}
	if got := f.post(bytes.Repeat([]byte{0}, maxBodyBytes+1), nil); got.Code != http.StatusRequestEntityTooLarge {
		t.Errorf("oversized = %d, want 413", got.Code)
	}
	wrongType := httptest.NewRecorder()
	req := httptest.NewRequest(http.MethodPost, opampPath, bytes.NewReader(valid))
	req.Header.Set("Content-Type", "application/json")
	f.router.ServeHTTP(wrongType, req)
	if wrongType.Code != http.StatusUnsupportedMediaType {
		t.Errorf("json = %d, want 415", wrongType.Code)
	}

	var gz bytes.Buffer
	w := gzip.NewWriter(&gz)
	_, _ = w.Write(valid)
	_ = w.Close()
	if got := f.post(gz.Bytes(), map[string]string{"Content-Encoding": "gzip"}); got.Code != http.StatusOK {
		t.Errorf("gzip = %d, want 200", got.Code)
	}
}

type nopLogger struct{}

func (nopLogger) Debugf(context.Context, string, ...interface{}) {}
func (nopLogger) Errorf(context.Context, string, ...interface{}) {}

// TestOpampGoClientInterop drives the handler with opamp-go's own HTTP client, which omits unchanged state from
// its polls: the server's ReportFullState answer must bring the description back so rule changes still arrive.
func TestOpampGoClientInterop(t *testing.T) {
	f := newOpampFixture(t)
	ruleId := f.rule("Console off", `{}`, `{"signals":{"console":{"mode":"off"}}}`)
	server := httptest.NewServer(f.router)
	defer server.Close()

	for _, compression := range []bool{false, true} {
		configs := make(chan *protobufs.AgentRemoteConfig, 8)
		opamp := client.NewHTTP(nopLogger{})
		if err := opamp.SetAgentDescription(browserDescription("2.0.0")); err != nil {
			t.Fatal(err)
		}
		opamp.SetPollingInterval(50 * time.Millisecond)
		err := opamp.Start(context.Background(), types.StartSettings{
			OpAMPServerURL:    server.URL + opampPath,
			InstanceUid:       types.InstanceUid(uuid.Must(uuid.NewV7())),
			EnableCompression: compression,
			Capabilities: protobufs.AgentCapabilities_AgentCapabilities_ReportsStatus |
				protobufs.AgentCapabilities_AgentCapabilities_AcceptsRemoteConfig |
				protobufs.AgentCapabilities_AgentCapabilities_ReportsRemoteConfig,
			Callbacks: types.Callbacks{
				OnMessage: func(_ context.Context, msg *types.MessageData) {
					if msg.RemoteConfig != nil {
						configs <- msg.RemoteConfig
					}
				},
			},
		})
		if err != nil {
			t.Fatal(err)
		}

		first := waitForConfig(t, configs)
		if !bytes.Contains(first.Config.ConfigMap[ConfigMapKey].Body, []byte(`"console":{"mode":"off"}`)) {
			t.Fatalf("unexpected first config: %s", first.Config.ConfigMap[ConfigMapKey].Body)
		}
		_ = opamp.SetRemoteConfigStatus(&protobufs.RemoteConfigStatus{
			LastRemoteConfigHash: first.ConfigHash, Status: protobufs.RemoteConfigStatuses_RemoteConfigStatuses_APPLIED,
		})

		_, err = db.ExecuteTransaction(func(tx *sql.Tx) (struct{}, error) {
			rule, err := transactional.SdkConfigRepository.FindRule(tx, f.project.Id, ruleId)
			if err != nil {
				return struct{}{}, err
			}
			rule.Settings = models.JSONText(`{"signals":{"console":{"mode":"stream"}}}`)
			return struct{}{}, transactional.SdkConfigRepository.UpdateRule(tx, rule)
		})
		if err != nil {
			t.Fatal(err)
		}
		cache.SdkConfigCache.Invalidate(f.project.Id)

		second := waitForConfig(t, configs)
		if bytes.Equal(second.ConfigHash, first.ConfigHash) || !bytes.Contains(second.Config.ConfigMap[ConfigMapKey].Body, []byte(`"console":{"mode":"stream"}`)) {
			t.Fatalf("rule change not delivered (compression=%v): %s", compression, second.Config.ConfigMap[ConfigMapKey].Body)
		}
		_ = opamp.Stop(context.Background())

		_, _ = db.ExecuteTransaction(func(tx *sql.Tx) (struct{}, error) {
			rule, _ := transactional.SdkConfigRepository.FindRule(tx, f.project.Id, ruleId)
			rule.Settings = models.JSONText(`{"signals":{"console":{"mode":"off"}}}`)
			return struct{}{}, transactional.SdkConfigRepository.UpdateRule(tx, rule)
		})
		cache.SdkConfigCache.Invalidate(f.project.Id)
	}
}

func waitForConfig(t *testing.T, configs <-chan *protobufs.AgentRemoteConfig) *protobufs.AgentRemoteConfig {
	t.Helper()
	select {
	case cfg := <-configs:
		return cfg
	case <-time.After(5 * time.Second):
		t.Fatal("no remote config within 5s")
		return nil
	}
}

// The Flutter SDK writes OpAMP messages with its own encoder; these are the bytes its tests pin (the same vector
// the browser SDK uses), so this exercises the real wire format end to end.
const flutterAgentToServerHex = "0a100195f2a000007000800000000000000110031a6f0a1a0a0c736572766963652e6e616d65120a0a0873686f702d776562121a0a0f736572766963652e76657273696f6e12070a05322e332e3112140a0e62726f777365722e6d6f62696c6512021001120b0a0573656174731202180c12120a05726174696f120921000000000000d03f2083603a060a02abcd100162370a19696f2e74726163657761792e73646b2e6275666665722f76310a1a696f2e74726163657761792e73646b2e636170747572652f7631"

func TestOpampServesFlutterProjects(t *testing.T) {
	f := newOpampFixture(t)
	f.project.Framework = "flutter"
	f.rule("stream app events", `{}`, `{"signals":{"custom":{"mode":"stream"}},"replay":{"captureMode":"wireframe"}}`)
	body, err := hex.DecodeString(flutterAgentToServerHex)
	if err != nil {
		t.Fatal(err)
	}
	response := f.post(body, map[string]string{instanceUidHeader: "0195f2a0-0000-7000-8000-000000000001"})
	if response.Code != http.StatusOK {
		t.Fatalf("got %d: %s", response.Code, response.Body.String())
	}
	var resp protobufs.ServerToAgent
	if err := proto.Unmarshal(response.Body.Bytes(), &resp); err != nil {
		t.Fatal(err)
	}
	doc := resp.GetRemoteConfig().GetConfig().GetConfigMap()["traceway"]
	if doc == nil || !strings.Contains(string(doc.GetBody()), `"custom":{"mode":"stream"`) || !strings.Contains(string(doc.GetBody()), `"captureMode":"wireframe"`) {
		t.Fatalf("a Flutter project must receive its remote settings, got %s", doc.GetBody())
	}
}

// The iOS SDK's tests pin the same AgentToServer bytes as the Flutter and browser SDKs.
func TestOpampServesIosProjects(t *testing.T) {
	f := newOpampFixture(t)
	f.project.Framework = "ios"
	f.rule("stream app events", `{}`, `{"signals":{"custom":{"mode":"stream"}},"replay":{"mode":"stream"}}`)
	body, err := hex.DecodeString(flutterAgentToServerHex)
	if err != nil {
		t.Fatal(err)
	}
	response := f.post(body, map[string]string{instanceUidHeader: "0195f2a0-0000-7000-8000-000000000001"})
	if response.Code != http.StatusOK {
		t.Fatalf("got %d: %s", response.Code, response.Body.String())
	}
	var resp protobufs.ServerToAgent
	if err := proto.Unmarshal(response.Body.Bytes(), &resp); err != nil {
		t.Fatal(err)
	}
	doc := resp.GetRemoteConfig().GetConfig().GetConfigMap()["traceway"]
	if doc == nil || !strings.Contains(string(doc.GetBody()), `"custom":{"mode":"stream"`) {
		t.Fatalf("an iOS project must receive its remote settings, got %s", doc.GetBody())
	}
}

// The Android SDK's OpAMP codec is checked against opamp-go with the same AgentToServer bytes.
func TestOpampServesAndroidProjects(t *testing.T) {
	f := newOpampFixture(t)
	f.project.Framework = "android"
	f.rule("stream app logs", `{}`, `{"signals":{"console":{"mode":"stream"}},"replay":{"mode":"stream"}}`)
	body, err := hex.DecodeString(flutterAgentToServerHex)
	if err != nil {
		t.Fatal(err)
	}
	// The bytes name this instance.
	response := f.post(body, map[string]string{instanceUidHeader: "0195f2a0-0000-7000-8000-000000000001"})
	if response.Code != http.StatusOK {
		t.Fatalf("got %d: %s", response.Code, response.Body.String())
	}
	var resp protobufs.ServerToAgent
	if err := proto.Unmarshal(response.Body.Bytes(), &resp); err != nil {
		t.Fatal(err)
	}
	doc := resp.GetRemoteConfig().GetConfig().GetConfigMap()["traceway"]
	if doc == nil || !strings.Contains(string(doc.GetBody()), `"console":{"mode":"stream"`) {
		t.Fatalf("an Android project must receive its remote settings, got %s", doc.GetBody())
	}
}

// The React Native SDK polls with the browser SDK's OpAMP client and declares its custom capabilities; the device
// it runs on is Android or iOS, which a rule can target.
func TestOpampServesReactNativeProjects(t *testing.T) {
	f := newOpampFixture(t)
	f.project.Framework = "react-native"
	f.rule("stream taps on iOS", `{"all":[{"key":"os.name","op":"eq","value":"ios"}]}`, `{"signals":{"userActions":{"mode":"stream"}},"replay":{"mode":"stream","images":"off"}}`)
	poll := func(osName string) map[string]any {
		uid := uuid.Must(uuid.NewV7())
		return remoteDocument(t, f.poll(&protobufs.AgentToServer{
			InstanceUid:  uid[:],
			Capabilities: sdkCapabilities,
			AgentDescription: &protobufs.AgentDescription{
				IdentifyingAttributes: []*protobufs.KeyValue{stringKV("service.name", "com.example.shop")},
				NonIdentifyingAttributes: []*protobufs.KeyValue{
					stringKV("service.version", "1.4.0"), stringKV("os.name", osName),
					stringKV("traceway.sdk.name", "@tracewayapp/react-native"),
				},
			},
			CustomCapabilities: &protobufs.CustomCapabilities{Capabilities: []string{
				"io.traceway.sdk.buffer/v1", "io.traceway.sdk.capture/v1", "io.traceway.sdk.sequence-triggers/v1",
			}},
		}))
	}

	doc := poll("ios")
	signals, _ := doc["signals"].(map[string]any)
	userActions, _ := signals["userActions"].(map[string]any)
	replay, _ := doc["replay"].(map[string]any)
	if userActions["mode"] != "stream" || replay["mode"] != "stream" || replay["images"] != "off" {
		t.Fatalf("a React Native project must receive its remote settings, got %v", doc)
	}
	if doc := poll("android"); len(doc) != 1 || doc["schemaVersion"].(float64) != 1 {
		t.Fatalf("a device the rule does not match gets the empty overlay, got %v", doc)
	}
}

func TestOpampRejectsUnsupportedProjects(t *testing.T) {
	f := newOpampFixture(t)
	for _, framework := range []string{"go", "nestjs", "nextjs", "opentelemetry", ""} {
		t.Run(framework, func(t *testing.T) {
			f.project.Framework = framework
			response := f.post(nil, nil)
			if response.Code != http.StatusForbidden {
				t.Fatalf("got %d: %s", response.Code, response.Body.String())
			}
		})
	}
}
