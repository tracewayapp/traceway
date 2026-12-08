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
// switched off registers none of its routes, so the organization's AI SRE
// endpoint answers 404 like any unknown path. It does not match ErrNotFound,
// whose meaning on the AI SRE routes is the request's own (an investigation's
// project without a repository, for one).
var ErrSREUnavailable = errors.New("AI SRE is not available on this server")

// sreUnavailable turns the 404 of a route every AI SRE server answers into
// ErrSREUnavailable.
func sreUnavailable(err error) error {
	if errors.Is(err, ErrNotFound) {
		return ErrSREUnavailable
	}
	return err
}

// SREAccount is an organization's AI SRE setup as the dashboard's AI SRE page
// reads it. Credits are the billing unit; Pricing.CreditCents converts them.
// Upstream: GET /api/organizations/:id/sre (Traceway Cloud only).
type SREAccount struct {
	Enabled       bool   `json:"enabled"`
	Status        string `json:"status"`
	PaidAvailable bool   `json:"paidAvailable"`
	Free          struct {
		Used  int `json:"used"`
		Total int `json:"total"`
	} `json:"free"`
	Month *struct {
		Used  int       `json:"used"`
		Limit int       `json:"limit"`
		Start time.Time `json:"start"`
		End   time.Time `json:"end"`
	} `json:"month"`
	Limit   int `json:"limit"`
	Pricing struct {
		CreditCents          int `json:"creditCents"`
		InvestigationCredits int `json:"investigationCredits"`
		AnswerCredits        int `json:"answerCredits"`
	} `json:"pricing"`
	Slack *struct {
		Channel string `json:"channel"`
	} `json:"slack"`
	Projects []struct {
		Project string `json:"project"`
		Name    string `json:"name"`
		Repo    string `json:"repo"`
		Profile string `json:"profile"`
	} `json:"projects"`
	// Investigations queued or running now.
	Working []SREReport `json:"working"`
}

// SREStatus is the summary the CLI and the MCP tools report.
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

// SREStep is the step a queued or running investigation is on.
func SREStep(status, phase string) string {
	switch phase {
	case "verify":
		return "Testing the fix"
	case "publish":
		return "Opening the fix on GitHub"
	}
	if status == "queued" {
		return "Waiting to start"
	}
	return "Finding the cause"
}

// SREWatch is one project and the repository AI SRE fixes it in.
type SREWatch struct {
	ProjectID    string `json:"projectId"`
	Name         string `json:"name"`
	Repository   string `json:"repository,omitempty"`
	PullRequests bool   `json:"pullRequests"`
}

// SREReport is one investigation.
type SREReport struct {
	ID          string     `json:"id"`
	ProjectID   string     `json:"project"`
	ProjectName string     `json:"projectName"`
	Issue       string     `json:"issue"`
	Subject     string     `json:"subject"`
	Source      string     `json:"source"`
	Status      string     `json:"status"`
	Phase       string     `json:"phase"`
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

// SREEnableResult says whether the add-on is on, or where a person finishes
// turning it on (an organization without a card on file adds one there).
type SREEnableResult struct {
	Active bool   `json:"active"`
	URL    string `json:"url,omitempty"`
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

// GetSRE reads an organization's AI SRE setup. Organization admins only.
func (c *Client) GetSRE(ctx context.Context, org int) (*SREAccount, error) {
	var out SREAccount
	if err := c.do(ctx, http.MethodGet, sreRoot(org), nil, &out); err != nil {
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

// SREUpdate is a change to an organization's AI SRE setup. The server keeps
// what it leaves out, so setting the limit never undoes a concurrent switch
// off, and switching never resets the limit.
type SREUpdate struct {
	Enabled *bool `json:"enabled,omitempty"`
	// LimitCredits is the monthly maximum in credits.
	LimitCredits *int `json:"limit,omitempty"`
}

// SetSRE applies an update. Writes name a project of the organization for
// Agent Access.
func (c *Client) SetSRE(ctx context.Context, org int, projectID string, update SREUpdate) error {
	return c.do(ctx, http.MethodPut, sreRoot(org)+"?projectId="+url.QueryEscape(projectID), update, nil)
}

// StartSRESubscription subscribes the organization to the AI SRE add-on with
// the card it already has with Stripe. Without one nothing is charged and the
// result names the dashboard page where a person adds a card.
func (c *Client) StartSRESubscription(ctx context.Context, org int, projectID string) (*SREEnableResult, error) {
	var out SREEnableResult
	err := c.do(ctx, http.MethodPost, sreRoot(org)+"/checkout?projectId="+url.QueryEscape(projectID), map[string]any{"savedCardOnly": true}, &out)
	if err != nil {
		return nil, err
	}
	return &out, nil
}

// InvestigateIssue asks AI SRE to investigate an issue (exception group hash)
// of a project connected to a repository, and returns the investigation id.
// requestID makes a retried call start one investigation. Its ErrNotFound
// means the project has no repository or the issue is not the project's.
func (c *Client) InvestigateIssue(ctx context.Context, org int, projectID, hash, requestID string) (string, error) {
	// A server without AI SRE answers 404 here too: asking the organization's
	// endpoint first keeps the two apart.
	if _, err := c.GetSRE(ctx, org); err != nil {
		return "", err
	}
	var out struct {
		ID string `json:"id"`
	}
	path := fmt.Sprintf("%s/projects/%s/investigate?projectId=%s", sreRoot(org), url.PathEscape(projectID), url.QueryEscape(projectID))
	if err := c.do(ctx, http.MethodPost, path, map[string]any{"issue": hash, "requestID": requestID}, &out); err != nil {
		return "", err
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
// organization already has with Stripe; without one it is on only for the
// free bug fixes left, if any, and the result points at the AI SRE page.
func (c *Client) SwitchSRE(ctx context.Context, org int, projectID string, on bool) (SRESwitchResult, error) {
	account, err := c.GetSRE(ctx, org)
	if err != nil {
		return SRESwitchResult{}, err
	}
	if err := c.SetSRE(ctx, org, projectID, SREUpdate{Enabled: &on}); err != nil {
		return SRESwitchResult{}, err
	}
	if !on {
		return SRESwitchResult{Message: "Successfully paused the AI SRE agent"}, nil
	}
	if account.PaidAvailable && account.Status != "active" {
		started, err := c.StartSRESubscription(ctx, org, projectID)
		if err != nil {
			return SRESwitchResult{}, err
		}
		if !started.Active {
			if s := SummarizeSRE(org, "", account); s.FreeFixesLeft > 0 {
				return SRESwitchResult{On: true, Message: fmt.Sprintf("The AI SRE agent is on for its %d free bug fixes left. To keep it going after them, add a card on its AI SRE page.", s.FreeFixesLeft), URL: started.URL}, nil
			}
			return SRESwitchResult{Message: "This organization has no card with Stripe yet. Finish enabling the AI SRE agent on its AI SRE page.", URL: started.URL}, nil
		}
	}
	return SRESwitchResult{On: true, Message: "Successfully enabled the AI SRE agent"}, nil
}

// SetSREMonthlyMax sets the most AI SRE may bill in a month, in dollars, and
// returns it in cents as stored (a whole number of credits). It sends only
// the limit, so AI SRE stays on or off as it is on the server.
func (c *Client) SetSREMonthlyMax(ctx context.Context, org int, projectID string, dollars float64) (int, error) {
	account, err := c.GetSRE(ctx, org)
	if err != nil {
		return 0, err
	}
	price := max(1, account.Pricing.CreditCents)
	credits := int(math.Round(dollars * 100 / float64(price)))
	// A maximum between two whole credits must never authorize the higher charge.
	if float64(credits*price)/100 > dollars {
		credits--
	}
	if err := c.SetSRE(ctx, org, projectID, SREUpdate{LimitCredits: &credits}); err != nil {
		return 0, err
	}
	return credits * price, nil
}

// SummarizeSRE turns the account into what an operator asks: is it on, what
// has it cost this month, which projects does it watch, and where to manage it.
func SummarizeSRE(org int, instanceURL string, a *SREAccount) SREStatus {
	s := SREStatus{
		OrganizationID:   org,
		BugFixCents:      a.Pricing.InvestigationCredits * a.Pricing.CreditCents,
		SlackAnswerCents: a.Pricing.AnswerCredits * a.Pricing.CreditCents,
		MonthlyMaxCents:  a.Limit * a.Pricing.CreditCents,
		Projects:         []SREWatch{},
		Working:          []SREWork{},
		PageURL:          fmt.Sprintf("%s/ai-sre?organizationId=%d", strings.TrimRight(instanceURL, "/"), org),
	}
	if per := a.Pricing.InvestigationCredits; per > 0 {
		s.FreeFixesLeft = max(0, (a.Free.Total-a.Free.Used)/per)
	}
	// AI SRE starts on its free bug fixes when GitHub is connected; the add-on
	// keeps it going after them.
	subscribed := a.Status == "active" || !a.PaidAvailable
	s.On = a.Enabled && (subscribed || s.FreeFixesLeft > 0)
	s.FreeOnly = s.On && !subscribed
	switch {
	case s.On:
		s.State = "on"
	case a.Status == "active":
		s.State = "off"
	default:
		s.State = "not_enabled"
	}
	if a.Month != nil {
		s.MonthSpentCents = a.Month.Used * a.Pricing.CreditCents
		s.MonthlyMaxCents = a.Month.Limit * a.Pricing.CreditCents
		end := a.Month.End
		s.MonthResets = &end
	}
	if a.Slack != nil {
		s.SlackChannel = a.Slack.Channel
	}
	for _, r := range a.Working {
		s.Working = append(s.Working, SREWork{Issue: r.Issue, Subject: r.Subject, ProjectName: r.ProjectName, Step: SREStep(r.Status, r.Phase), Started: r.Created})
	}
	for _, p := range a.Projects {
		s.Projects = append(s.Projects, SREWatch{ProjectID: p.Project, Name: p.Name, Repository: p.Repo, PullRequests: p.Repo != "" && p.Profile != "issue-only"})
	}
	return s
}
