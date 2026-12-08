//go:build write

package main

import (
	"errors"
	"fmt"
	"io"
	"math"
	"strconv"
	"strings"
	"text/tabwriter"

	"github.com/google/uuid"
	"github.com/spf13/cobra"

	"github.com/tracewayapp/traceway/cli/v2/internal/appdir"
	"github.com/tracewayapp/traceway/cli/v2/internal/config"
	"github.com/tracewayapp/traceway/cli/v2/internal/exitcode"
	"github.com/tracewayapp/traceway/cli/v2/internal/output"
	"github.com/tracewayapp/traceway/cli/v2/internal/state"
	"github.com/tracewayapp/traceway/cli/v2/pkg/client"
)

// AI SRE is Traceway Cloud's agent that investigates new errors and opens
// tested fixes in GitHub. Its commands exist only for a Cloud profile: they
// are listed when the current profile is Cloud, and refuse any other instance.
func newSRECmd() *cobra.Command {
	cmd := &cobra.Command{
		Use:   "sre",
		Short: "Traceway Cloud's AI SRE agent: status, reports, investigate an issue, turn it on or off",
		Long: "AI SRE investigates new errors in a project's GitHub repository and opens a draft pull request whose fix passed the repository's tests, or a GitHub issue with the suggested change. " +
			"It is part of Traceway Cloud (" + client.CloudHost + ") and is set up per organization on the dashboard's AI SRE page (GitHub, Slack, a card). " +
			"These commands act on the organization of the current project.",
		Hidden: !cloudProfile(),
	}
	cmd.AddCommand(newSREStatusCmd(), newSREReportsCmd(), newSREInvestigateCmd(), newSRESwitchCmd(true), newSRESwitchCmd(false), newSRELimitCmd())
	return cmd
}

// cloudProfile reports whether the current profile, before flags are parsed,
// is Traceway Cloud.
func cloudProfile() bool {
	cfg, err := config.Load()
	if err != nil {
		return false
	}
	st, err := state.Load()
	if err != nil {
		return false
	}
	p, ok := cfg.Profiles[resolveProfileName(st)]
	return ok && client.IsCloud(p.URL)
}

// sreSession loads the session and the organization of its project, and
// refuses an instance that is not Traceway Cloud.
func sreSession(cmd *cobra.Command) (*session, int, output.Mode, error) {
	mode := output.ResolveMode(flagOutput, output.StdoutIsTerminal())
	sess, err := loadSession()
	if err != nil {
		return nil, 0, mode, renderSessionError(cmd.ErrOrStderr(), mode, err)
	}
	if !client.IsCloud(sess.URL) {
		env := output.ErrorEnvelope{
			Code:     "not_available",
			Message:  "AI SRE is part of Traceway Cloud (" + client.CloudHost + "), and this profile is " + sess.URL,
			Hint:     appdir.Binary + " login --url https://" + client.CloudHost,
			ExitCode: exitcode.Usage,
		}
		_ = output.RenderError(cmd.ErrOrStderr(), mode, env)
		return nil, 0, mode, newCLIError(env.ExitCode, env.Code)
	}
	org, err := sess.Client().ProjectOrganization(cmd.Context(), sess.ProjectID)
	if err != nil {
		return nil, 0, mode, renderAPIError(cmd.ErrOrStderr(), mode, err, false)
	}
	return sess, org, mode, nil
}

func renderSRE(cmd *cobra.Command, mode output.Mode, v any, table func(w io.Writer) error) error {
	switch mode {
	case output.ModeJSON:
		return output.RenderJSON(cmd.OutOrStdout(), v, output.ParseFieldsFlag(flagFields))
	case output.ModeYAML:
		return output.RenderYAML(cmd.OutOrStdout(), v, output.ParseFieldsFlag(flagFields))
	}
	return table(cmd.OutOrStdout())
}

func dollars(cents int) string { return fmt.Sprintf("$%.2f", float64(cents)/100) }

func newSREStatusCmd() *cobra.Command {
	return &cobra.Command{
		Use:   "status",
		Short: "Whether AI SRE is on, this month's spend, free bug fixes left, and the repository of each project",
		Args:  cobra.NoArgs,
		RunE: func(cmd *cobra.Command, _ []string) error {
			sess, org, mode, err := sreSession(cmd)
			if err != nil {
				return err
			}
			account, err := sess.Client().GetSRE(cmd.Context(), org)
			if err != nil {
				return renderAPIError(cmd.ErrOrStderr(), mode, err, false)
			}
			s := client.SummarizeSRE(org, sess.URL, account)
			return renderSRE(cmd, mode, s, func(w io.Writer) error {
				states := map[string]string{"on": "on", "off": "off (paused)", "not_enabled": "not enabled"}
				state := states[s.State]
				if s.FreeOnly {
					state = "on for its free bug fixes; `sre enable` keeps it going after them"
				}
				_, _ = fmt.Fprintf(w, "AI SRE: %s\n", state)
				month := dollars(s.MonthSpentCents) + " of " + dollars(s.MonthlyMaxCents)
				if s.MonthResets != nil {
					month += ", resets " + s.MonthResets.Format("Jan 2")
				}
				_, _ = fmt.Fprintf(w, "This month: %s\n", month)
				_, _ = fmt.Fprintf(w, "Free bug fixes left: %d\n", s.FreeFixesLeft)
				_, _ = fmt.Fprintf(w, "Prices: %s per bug fix, %s per Slack answer; failed or canceled work is free\n", dollars(s.BugFixCents), dollars(s.SlackAnswerCents))
				if s.SlackChannel != "" {
					_, _ = fmt.Fprintf(w, "Slack: %s\n", s.SlackChannel)
				}
				if len(s.Working) > 0 {
					_, _ = fmt.Fprintln(w, "Working on:")
					for _, r := range s.Working {
						_, _ = fmt.Fprintf(w, "  %s: %s in %s (issue %s, started %s)\n", r.Step, r.Subject, r.ProjectName, r.Issue, r.Started.Format("15:04"))
					}
				}
				_, _ = fmt.Fprintln(w, "Projects:")
				for _, p := range s.Projects {
					switch {
					case p.Repository == "":
						_, _ = fmt.Fprintf(w, "  %s: not watched\n", p.Name)
					case p.PullRequests:
						_, _ = fmt.Fprintf(w, "  %s → %s (pull requests)\n", p.Name, p.Repository)
					default:
						_, _ = fmt.Fprintf(w, "  %s → %s (GitHub issues)\n", p.Name, p.Repository)
					}
				}
				_, err := fmt.Fprintf(w, "Manage: %s\n", s.PageURL)
				return err
			})
		},
	}
}

func newSREReportsCmd() *cobra.Command {
	var page, size int
	cmd := &cobra.Command{
		Use:   "reports",
		Short: "AI SRE investigations in the organization, newest first",
		Args:  cobra.NoArgs,
		RunE: func(cmd *cobra.Command, _ []string) error {
			if page < 1 || size < 1 || size > 100 {
				mode := output.ResolveMode(flagOutput, output.StdoutIsTerminal())
				return renderUsageError(cmd.ErrOrStderr(), mode, "--page must be 1 or more and --page-size 1 to 100", appdir.Binary+" sre reports --page 1 --page-size 20")
			}
			sess, org, mode, err := sreSession(cmd)
			if err != nil {
				return err
			}
			out, err := sess.Client().ListSREReports(cmd.Context(), org, client.PaginationParams{Page: page, PageSize: size})
			if err != nil {
				return renderAPIError(cmd.ErrOrStderr(), mode, err, false)
			}
			return renderSRE(cmd, mode, out, func(w io.Writer) error {
				tw := tabwriter.NewWriter(w, 0, 4, 2, ' ', 0)
				_, _ = fmt.Fprintln(tw, "STARTED\tPROJECT\tISSUE\tRESULT\tTITLE\tLINK")
				for _, r := range out.Reports {
					_, _ = fmt.Fprintf(tw, "%s\t%s\t%s\t%s\t%s\t%s\n", r.Created.Format("2006-01-02 15:04"), r.ProjectName, r.Issue, reportResult(r), firstNonEmpty(r.Title, r.Subject), r.URL)
				}
				if err := tw.Flush(); err != nil {
					return err
				}
				_, err := fmt.Fprintf(w, "Page %d, %d reports in all\n", out.Page, out.Total)
				return err
			})
		},
	}
	cmd.Flags().IntVar(&page, "page", 1, "Page number")
	cmd.Flags().IntVar(&size, "page-size", 20, "Reports per page (1 to 100)")
	return cmd
}

func reportResult(r client.SREReport) string {
	switch r.Status {
	case "queued", "running":
		return strings.ToLower(client.SREStep(r.Status, r.Phase))
	case "failed":
		return "failed, not charged"
	case "canceled":
		return "canceled"
	}
	switch r.Outcome {
	case "pull_request":
		return "pull request"
	case "issue":
		return "GitHub issue"
	}
	return "done"
}

func firstNonEmpty(values ...string) string {
	for _, v := range values {
		if v != "" {
			return v
		}
	}
	return ""
}

// investigateNotFound explains the API's 404 for an investigation.
const investigateNotFound = "this project is not connected to a repository on the AI SRE page, or the issue is not in this project"

func newSREInvestigateCmd() *cobra.Command {
	return &cobra.Command{
		Use:   "investigate <hash>",
		Short: "Ask AI SRE to investigate an issue of the current project (billed after the free bug fixes)",
		Args:  cobra.ExactArgs(1),
		RunE: func(cmd *cobra.Command, args []string) error {
			hash := strings.ToLower(strings.TrimSpace(args[0]))
			if len(hash) != 16 || strings.Trim(hash, "0123456789abcdef") != "" {
				mode := output.ResolveMode(flagOutput, output.StdoutIsTerminal())
				return renderUsageError(cmd.ErrOrStderr(), mode, "the issue hash is 16 hex characters, as 'exceptions list' shows it", appdir.Binary+" exceptions list")
			}
			sess, org, mode, err := sreSession(cmd)
			if err != nil {
				return err
			}
			if err := confirmMutation(cmd, []string{
				"About to ask AI SRE to investigate issue " + hash + " in project " + sess.ProjectID + ".",
				"It is billed after the organization's free bug fixes; failed investigations are free.",
			}); err != nil {
				return err
			}
			id, err := sess.Client().InvestigateIssue(cmd.Context(), org, sess.ProjectID, hash, uuid.NewString())
			if errors.Is(err, client.ErrNotFound) {
				env := output.ErrorEnvelope{Code: "not_found", Message: investigateNotFound, Hint: appdir.Binary + " sre status; " + appdir.Binary + " exceptions show " + hash, ExitCode: exitcode.NotFound}
				_ = output.RenderError(cmd.ErrOrStderr(), mode, env)
				return newCLIError(env.ExitCode, env.Code)
			}
			if err != nil {
				return renderAPIError(cmd.ErrOrStderr(), mode, err, false)
			}
			result := map[string]any{"status": "started", "investigationId": id, "issue": hash, "message": "Successfully started the Investigation"}
			return renderSRE(cmd, mode, result, func(w io.Writer) error {
				_, err := fmt.Fprintf(w, "Successfully started the Investigation %s. Follow it with '%s sre reports'.\n", id, appdir.Binary)
				return err
			})
		},
	}
}

func newSRESwitchCmd(on bool) *cobra.Command {
	use, short := "enable", "Turn AI SRE on for the organization (subscribes the add-on with the card on file)"
	if !on {
		use, short = "disable", "Turn AI SRE off for the organization (pauses it; billing stays set up)"
	}
	return &cobra.Command{
		Use:   use,
		Short: short,
		Args:  cobra.NoArgs,
		RunE: func(cmd *cobra.Command, _ []string) error {
			sess, org, mode, err := sreSession(cmd)
			if err != nil {
				return err
			}
			summary := "About to turn AI SRE off for organization " + strconv.Itoa(org) + ". It stops investigating errors and answering in Slack."
			if on {
				summary = "About to turn AI SRE on for organization " + strconv.Itoa(org) + ". The first bug fixes are free, then each is billed through Stripe."
			}
			if err := confirmMutation(cmd, []string{summary}); err != nil {
				return err
			}
			out, err := sess.Client().SwitchSRE(cmd.Context(), org, sess.ProjectID, on)
			if err != nil {
				return renderAPIError(cmd.ErrOrStderr(), mode, err, false)
			}
			return renderSRE(cmd, mode, out, func(w io.Writer) error {
				if out.URL != "" {
					_, err := fmt.Fprintf(w, "%s\n%s\n", out.Message, out.URL)
					return err
				}
				_, err := fmt.Fprintln(w, out.Message)
				return err
			})
		},
	}
}

func newSRELimitCmd() *cobra.Command {
	return &cobra.Command{
		Use:   "limit <dollars>",
		Short: "Set the most AI SRE may bill the organization in a month, in US dollars",
		Args:  cobra.ExactArgs(1),
		RunE: func(cmd *cobra.Command, args []string) error {
			// ParseFloat accepts NaN and Inf, which no comparison below refuses.
			amount, err := strconv.ParseFloat(strings.TrimPrefix(args[0], "$"), 64)
			if err != nil || math.IsNaN(amount) || math.IsInf(amount, 0) || amount < 0 || amount > 100000 {
				mode := output.ResolveMode(flagOutput, output.StdoutIsTerminal())
				return renderUsageError(cmd.ErrOrStderr(), mode, "the monthly maximum is a dollar amount from 0 to 100000", appdir.Binary+" sre limit 50")
			}
			sess, org, mode, err := sreSession(cmd)
			if err != nil {
				return err
			}
			if err := confirmMutation(cmd, []string{fmt.Sprintf("About to set AI SRE's monthly maximum to $%.2f for organization %d.", amount, org)}); err != nil {
				return err
			}
			cents, err := sess.Client().SetSREMonthlyMax(cmd.Context(), org, sess.ProjectID, amount)
			if err != nil {
				return renderAPIError(cmd.ErrOrStderr(), mode, err, false)
			}
			result := map[string]any{"monthlyMaxCents": cents, "message": "Successfully updated the Monthly Maximum"}
			return renderSRE(cmd, mode, result, func(w io.Writer) error {
				_, err := fmt.Fprintf(w, "Successfully updated the Monthly Maximum to %s.\n", dollars(cents))
				return err
			})
		},
	}
}
