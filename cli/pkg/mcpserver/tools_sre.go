package mcpserver

import (
	"context"
	"errors"
	"fmt"
	"math"
	"regexp"

	"github.com/google/uuid"
	"github.com/modelcontextprotocol/go-sdk/mcp"

	"github.com/tracewayapp/traceway/cli/v2/pkg/client"
)

// AI SRE, the agent that investigates new errors and opens tested fixes in
// GitHub, exists only on Traceway Cloud, so these tools are registered only
// when the instance is Cloud (client.IsCloud). The setup it needs (GitHub,
// Slack, a card) stays in the dashboard's AI SRE page.
func (s *server) addSREReadTools(srv *mcp.Server) {
	mcp.AddTool(srv, &mcp.Tool{
		Name:         "get_ai_sre",
		OutputSchema: outSchema[client.SREStatus](),
		Description:  "Traceway Cloud's AI SRE agent for the project's organization: whether it is on, what it is working on now (each investigation and its step), this month's spend against the monthly maximum (cents), free bug fixes left, the price of a bug fix and of a Slack answer, the Slack channel, and which repository each project is fixed in (empty repository: not watched). Organization admins only. Setup (GitHub, Slack, a card) happens on pageUrl in the dashboard.",
		Annotations:  readOnly(),
	}, s.getAISRE)

	mcp.AddTool(srv, &mcp.Tool{
		Name:         "list_ai_sre_reports",
		OutputSchema: outSchema[client.SREReportsPage](),
		Description:  "AI SRE investigations in the project's organization, newest first: the issue hash, status (queued, running, completed, failed, canceled), outcome (pull_request or issue), the fix's title and its GitHub link. Failed and canceled investigations are not charged.",
		Annotations:  readOnly(),
	}, s.listAISREReports)
}

func (s *server) addSREWriteTools(srv *mcp.Server) {
	mcp.AddTool(srv, &mcp.Tool{
		Name:         "investigate_issue",
		OutputSchema: outSchema[investigateResult](),
		Description:  "Ask Traceway Cloud's AI SRE agent to investigate an issue by its exception hash: it finds the cause in the project's GitHub repository and opens a draft pull request whose fix passed the repository's tests, or a GitHub issue with the suggested change. MUTATING and billed after the organization's free bug fixes (see get_ai_sre). Only call when the user asked for an investigation. The project must be connected to a repository on the AI SRE page.",
		// Not idempotent: once an investigation is done, another call starts
		// (and may bill) a new one.
		Annotations: mutatingRepeatable(),
	}, s.investigateIssue)

	mcp.AddTool(srv, &mcp.Tool{
		Name:         "set_ai_sre_enabled",
		OutputSchema: outSchema[client.SRESwitchResult](),
		Description:  "Turn Traceway Cloud's AI SRE agent on or off for the project's organization. MUTATING. Off pauses it and keeps its billing; on resumes it, or subscribes the add-on with the card the organization already has with Stripe. Without a card nothing is charged: the result's url is the dashboard page where a person adds one. Only call when the user asked to turn it on or off.",
		Annotations:  mutating(),
	}, s.setAISREEnabled)

	mcp.AddTool(srv, &mcp.Tool{
		Name:         "set_ai_sre_monthly_limit",
		OutputSchema: outSchema[sreLimitResult](),
		Description:  "Set the most Traceway Cloud's AI SRE agent may bill the organization in a month, in US dollars. MUTATING. When it is reached, AI SRE stops until the next billing month. Only call with an amount the user gave.",
		Annotations:  mutating(),
	}, s.setAISREMonthlyLimit)
}

type investigateIn struct {
	projectIn
	Hash string `json:"hash" jsonschema:"The issue's exception group hash: 16 hex characters."`
}

type investigateResult struct {
	Status          string `json:"status"`
	InvestigationID string `json:"investigationId"`
	Message         string `json:"message"`
}

type sreEnabledIn struct {
	projectIn
	Enabled bool `json:"enabled" jsonschema:"true turns AI SRE on, false turns it off."`
}

type sreLimitIn struct {
	projectIn
	Dollars float64 `json:"dollars" jsonschema:"The monthly maximum in US dollars, 0 to 100000."`
}

type sreLimitResult struct {
	MonthlyMaxCents int    `json:"monthlyMaxCents"`
	Message         string `json:"message"`
}

type sreReportsIn struct {
	projectIn
	pageIn
}

var issueHash = regexp.MustCompile(`^[0-9a-f]{16}$`)

// sreTarget resolves the project and its organization; AI SRE is set up per organization.
func (s *server) sreTarget(ctx context.Context, req *mcp.CallToolRequest, override string) (*client.Client, string, int, error) {
	projectID, err := s.project(override)
	if err != nil {
		return nil, "", 0, err
	}
	c := s.client(req)
	org, err := c.ProjectOrganization(ctx, projectID)
	if err != nil {
		return nil, "", 0, s.apiErr(err)
	}
	return c, projectID, org, nil
}

func (s *server) getAISRE(ctx context.Context, req *mcp.CallToolRequest, in projectIn) (*mcp.CallToolResult, any, error) {
	c, _, org, err := s.sreTarget(ctx, req, in.ProjectID)
	if err != nil {
		return nil, nil, err
	}
	account, err := c.GetSRE(ctx, org)
	if err != nil {
		return nil, nil, s.apiErr(err)
	}
	return nil, client.SummarizeSRE(org, s.cfg.InstanceURL, account), nil
}

func (s *server) listAISREReports(ctx context.Context, req *mcp.CallToolRequest, in sreReportsIn) (*mcp.CallToolResult, any, error) {
	page, err := in.pageIn.resolve()
	if err != nil {
		return nil, nil, err
	}
	c, _, org, err := s.sreTarget(ctx, req, in.ProjectID)
	if err != nil {
		return nil, nil, err
	}
	out, err := c.ListSREReports(ctx, org, page)
	if err != nil {
		return nil, nil, s.apiErr(err)
	}
	return nil, out, nil
}

func (s *server) investigateIssue(ctx context.Context, req *mcp.CallToolRequest, in investigateIn) (*mcp.CallToolResult, any, error) {
	if !issueHash.MatchString(in.Hash) {
		return nil, nil, usageErrf("hash must be an exception group hash: 16 lowercase hex characters")
	}
	c, projectID, org, err := s.sreTarget(ctx, req, in.ProjectID)
	if err != nil {
		return nil, nil, err
	}
	id, err := c.InvestigateIssue(ctx, org, projectID, in.Hash, uuid.NewString())
	if errors.Is(err, client.ErrNotFound) {
		return nil, nil, errors.New("error=not_found: the project is not connected to a repository on the AI SRE page, or the issue is not in this project. Hint: check get_ai_sre for the project's repository and get_exception for the hash")
	}
	if err != nil {
		return nil, nil, s.apiErr(err)
	}
	return nil, investigateResult{Status: "started", InvestigationID: id, Message: "Successfully started the Investigation. Its pull request or GitHub issue appears in the AI SRE reports in a few minutes."}, nil
}

func (s *server) setAISREEnabled(ctx context.Context, req *mcp.CallToolRequest, in sreEnabledIn) (*mcp.CallToolResult, any, error) {
	c, projectID, org, err := s.sreTarget(ctx, req, in.ProjectID)
	if err != nil {
		return nil, nil, err
	}
	out, err := c.SwitchSRE(ctx, org, projectID, in.Enabled)
	if err != nil {
		return nil, nil, s.apiErr(err)
	}
	return nil, out, nil
}

func (s *server) setAISREMonthlyLimit(ctx context.Context, req *mcp.CallToolRequest, in sreLimitIn) (*mcp.CallToolResult, any, error) {
	if in.Dollars < 0 || in.Dollars > 100000 || math.IsNaN(in.Dollars) {
		return nil, nil, usageErrf("dollars must be between 0 and 100000")
	}
	c, projectID, org, err := s.sreTarget(ctx, req, in.ProjectID)
	if err != nil {
		return nil, nil, err
	}
	cents, err := c.SetSREMonthlyMax(ctx, org, projectID, in.Dollars)
	if err != nil {
		return nil, nil, s.apiErr(err)
	}
	return nil, sreLimitResult{MonthlyMaxCents: cents, Message: fmt.Sprintf("Successfully updated the Monthly Maximum to $%.2f", float64(cents)/100)}, nil
}
