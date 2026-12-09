package client

import (
	"context"
	"errors"
	"fmt"
	"math"
	"net/http"
	"net/url"
	"os"
	"strings"
	"time"
)

// CloudHost is Traceway Cloud's host. AI SRE, the agent that investigates new
// errors and opens tested fixes in GitHub, exists only there.
const CloudHost = "cloud.tracewayapp.com"

// IsCloud reports whether instanceURL is Traceway Cloud. TRACEWAY_CLOUD_ORIGIN
// names one more origin (scheme and host) to treat as Cloud, for running a
// Cloud build locally.
func IsCloud(instanceURL string) bool {
	u, err := url.Parse(strings.TrimSpace(instanceURL))
	if err != nil || u.Host == "" {
		return false
	}
	if strings.EqualFold(u.Hostname(), CloudHost) {
		return true
	}
	extra, err := url.Parse(strings.TrimSpace(os.Getenv("TRACEWAY_CLOUD_ORIGIN")))
	return err == nil && extra.Host != "" && strings.EqualFold(extra.Scheme, u.Scheme) && strings.EqualFold(extra.Host, u.Host)
}

// ErrSREUnavailable means the server runs no AI SRE: a Cloud server with it
// switched off registers none of its routes, so they answer 404 like any
// unknown path. Cloud refuses a request it does not take with another status
// (422 and the reason), so on these routes a 404 means only this.
var ErrSREUnavailable = errors.New("AI SRE is not available on this server")

// sreUnavailable turns the 404 of a route every AI SRE server answers into
// ErrSREUnavailable.
func sreUnavailable(err error) error {
	if errors.Is(err, ErrNotFound) {
		return ErrSREUnavailable
	}
	return err
}

// SREStatus is what the CLI and the MCP tools report of AI SRE. Traceway Cloud
// works it out, so its rules (when AI SRE is on, the free bug fixes, prices)
// change without a CLI release; this type is the shape it answers in.
// Upstream: GET /api/organizations/:id/sre/status (Traceway Cloud only).
type SREStatus struct {
	OrganizationID int    `json:"organizationId"`
	On             bool   `json:"on"`
	State          string `json:"state" jsonschema:"on, off (switched off by an admin), or not_enabled (never turned on, or its free bug fixes are used)"`
	FreeOnly       bool   `json:"freeOnly,omitempty" jsonschema:"on only for its free bug fixes: once they are used it stops until the add-on is turned on"`
	FreeFixesLeft  int    `json:"freeFixesLeft"`
	// The current billing month, when the add-on is subscribed.
	MonthSpentCents  int        `json:"monthSpentCents"`
	MonthlyMaxCents  int        `json:"monthlyMaxCents"`
	MonthResets      *time.Time `json:"monthResets,omitempty"`
	BugFixCents      int        `json:"bugFixCents"`
	SlackAnswerCents int        `json:"slackAnswerCents"`
	SlackChannel     string     `json:"slackChannel,omitempty"`
	Projects         []SREWatch `json:"projects"`
	// What it is working on now: each investigation and the step it is on.
	Working []SREWork `json:"working"`
	PageURL string    `json:"pageUrl"`
}

// SREWork is an investigation in progress.
type SREWork struct {
	Issue       string    `json:"issue"`
	Subject     string    `json:"subject"`
	ProjectName string    `json:"projectName"`
	Step        string    `json:"step" jsonschema:"Waiting to start, Finding the cause, Testing the fix, or Opening the fix on GitHub"`
	Started     time.Time `json:"started"`
}

// SREWatch is one project and the repository AI SRE fixes it in.
type SREWatch struct {
	ProjectID    string `json:"projectId"`
	Name         string `json:"name"`
	Repository   string `json:"repository,omitempty"`
	PullRequests bool   `json:"pullRequests"`
}

// SREReport is one investigation. Step is the step a queued or running one is
// on, in a few words.
type SREReport struct {
	ID          string     `json:"id"`
	ProjectID   string     `json:"project"`
	ProjectName string     `json:"projectName"`
	Issue       string     `json:"issue"`
	Subject     string     `json:"subject"`
	Source      string     `json:"source"`
	Status      string     `json:"status"`
	Phase       string     `json:"phase"`
	Step        string     `json:"step,omitempty"`
	Outcome     string     `json:"outcome"`
	Title       string     `json:"title"`
	URL         string     `json:"url"`
	Created     time.Time  `json:"created"`
	Completed   *time.Time `json:"completed"`
}

// SREReportsPage is one page of an organization's investigations, newest first.
type SREReportsPage struct {
	Reports  []SREReport `json:"runs"`
	Total    int         `json:"total"`
	Page     int         `json:"page"`
	PageSize int         `json:"pageSize"`
}

// ProjectOrganization returns the id of the organization a project belongs to.
func (c *Client) ProjectOrganization(ctx context.Context, projectID string) (int, error) {
	projects, err := c.ListProjects(ctx)
	if err != nil {
		return 0, err
	}
	for _, p := range projects {
		if p.ID == projectID && p.OrganizationID != 0 {
			return p.OrganizationID, nil
		}
	}
	return 0, fmt.Errorf("%w: project %s", ErrNotFound, projectID)
}

func sreRoot(org int) string { return fmt.Sprintf("/api/organizations/%d/sre", org) }

// GetSREStatus reads an organization's AI SRE status. Organization admins only.
func (c *Client) GetSREStatus(ctx context.Context, org int) (*SREStatus, error) {
	var out SREStatus
	if err := c.do(ctx, http.MethodGet, sreRoot(org)+"/status", nil, &out); err != nil {
		return nil, sreUnavailable(err)
	}
	return &out, nil
}

// ListSREReports lists an organization's investigations, newest first.
func (c *Client) ListSREReports(ctx context.Context, org int, p PaginationParams) (*SREReportsPage, error) {
	var out SREReportsPage
	path := fmt.Sprintf("%s/runs?page=%d&pageSize=%d", sreRoot(org), p.Page, p.PageSize)
	if err := c.do(ctx, http.MethodGet, path, nil, &out); err != nil {
		return nil, sreUnavailable(err)
	}
	return &out, nil
}

// The writes name a project of the organization (projectId) for Agent Access.

// InvestigateIssue asks AI SRE to investigate an issue (exception group hash)
// of a project connected to a repository, and returns the investigation id.
// requestID makes a retried call start one investigation. A project without a
// repository, or an issue that is not the project's, is a 422 with the reason.
func (c *Client) InvestigateIssue(ctx context.Context, org int, projectID, hash, requestID string) (string, error) {
	var out struct {
		ID string `json:"id"`
	}
	path := fmt.Sprintf("%s/projects/%s/investigate?projectId=%s", sreRoot(org), url.PathEscape(projectID), url.QueryEscape(projectID))
	if err := c.do(ctx, http.MethodPost, path, map[string]any{"issue": hash, "requestID": requestID}, &out); err != nil {
		return "", sreUnavailable(err)
	}
	return out.ID, nil
}

// SRESwitchResult is what switching AI SRE on or off came to.
type SRESwitchResult struct {
	On      bool   `json:"on"`
	Message string `json:"message"`
	// URL is the AI SRE page, when a person has to add a card there to finish.
	URL string `json:"url,omitempty"`
}

// SwitchSRE turns AI SRE on or off. Off pauses it and keeps the add-on's
// subscription. On resumes it, or subscribes the add-on with the card the
// organization already has with Stripe; without one the result says what it
// came to and links the AI SRE page. It never charges a new card.
func (c *Client) SwitchSRE(ctx context.Context, org int, projectID string, on bool) (SRESwitchResult, error) {
	var out SRESwitchResult
	if err := c.do(ctx, http.MethodPost, sreRoot(org)+"/switch?projectId="+url.QueryEscape(projectID), map[string]bool{"enabled": on}, &out); err != nil {
		return SRESwitchResult{}, sreUnavailable(err)
	}
	return out, nil
}

// SetSREMonthlyMax sets the most AI SRE may bill in a month, in dollars, and
// returns it in cents as stored: Cloud rounds it down to what it bills in. It
// sends only the limit, so AI SRE stays on or off as it is on the server.
func (c *Client) SetSREMonthlyMax(ctx context.Context, org int, projectID string, dollars float64) (int, error) {
	// Rounded down: a maximum is never raised. The margin keeps 0.29 from
	// reading as 28.999… cents.
	cents := int(math.Floor(dollars*100 + 1e-6))
	var out struct {
		MonthlyMaxCents int `json:"monthlyMaxCents"`
	}
	if err := c.do(ctx, http.MethodPut, sreRoot(org)+"?projectId="+url.QueryEscape(projectID), map[string]int{"monthlyMaxCents": cents}, &out); err != nil {
		return 0, sreUnavailable(err)
	}
	return out.MonthlyMaxCents, nil
}
