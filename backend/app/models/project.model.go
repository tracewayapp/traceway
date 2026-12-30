package models

import (
	"database/sql/driver"
	"encoding/json"
	"fmt"
	"github.com/tracewayapp/traceway/backend/v2/app/config"
	"time"

	"github.com/google/uuid"
)

type StringSlice []string

func (s *StringSlice) Scan(src any) error {
	var data []byte
	switch v := src.(type) {
	case nil:
		*s = nil
		return nil
	case string:
		data = []byte(v)
	case []byte:
		data = v
	default:
		return fmt.Errorf("StringSlice.Scan: unsupported type %T", src)
	}
	if len(data) == 0 {
		*s = nil
		return nil
	}
	return json.Unmarshal(data, s)
}

func (s StringSlice) Value() (driver.Value, error) {
	if len(s) == 0 {
		return "[]", nil
	}
	b, err := json.Marshal(s)
	if err != nil {
		return nil, err
	}
	return string(b), nil
}

// ReadOnlyTokenMask stands in for the token of a project when the reader may not send data to it.
const ReadOnlyTokenMask = "read-only-hidden-token"

type Project struct {
	Id                      uuid.UUID   `json:"id"`
	Name                    string      `json:"name"`
	Token                   string      `json:"token"`
	Framework               string      `json:"framework"`
	OrganizationId          *int        `json:"organizationId"`
	CreatedAt               time.Time   `json:"createdAt"`
	SourceMapToken          *string     `json:"sourceMapToken,omitempty"`
	DropHealthyHealthchecks bool        `json:"dropHealthyHealthchecks"`
	HealthcheckPaths        StringSlice `json:"healthcheckPaths"`
	ProfileLabelAllowlist   StringSlice `json:"profileLabelAllowlist"`
	AiFlaggedTerms          StringSlice `json:"aiFlaggedTerms"`
	AiFlaggedLanguages      StringSlice `json:"aiFlaggedLanguages"`
}

func (p Project) ToProjectWithBackendUrl() *ProjectWithBackendUrl {
	return &ProjectWithBackendUrl{Project: p, BackendUrl: GetBackendUrl()}
}

func GetBackendUrl() string {
	if url := config.Config.AppBaseURL; url != "" {
		return url
	}
	return "https://cloud.tracewayapp.com"
}

// FrameworkUploadsBuildArtifacts reports whether the platform's release builds need an upload token: browser
// source maps, Flutter symbols, Android mappings and native libraries, iOS dSYMs. Such projects get one when they
// are created, so setup can hand it to the build with the ingest token.
func FrameworkUploadsBuildArtifacts(framework string) bool {
	switch framework {
	case "react", "svelte", "vuejs", "jquery", "flutter", "android", "ios":
		return true
	default:
		return false
	}
}

type ProjectWithBackendUrl struct {
	Project
	BackendUrl string `json:"backendUrl"`
	Role       string `json:"role"`
}
