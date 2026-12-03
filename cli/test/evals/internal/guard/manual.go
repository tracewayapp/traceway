// Package guard enforces the manual-only policy in code. `twevals run` starts
// a coding tool on that tool's own login, a subscription or an API key that
// no cap of ours can hold to a budget. So a run never starts in CI of any
// kind, and locally only after a confirmation typed on a terminal. The
// trigger checks keep workflows and everyday recipes from reaching it.
package guard

import (
	"bufio"
	"errors"
	"fmt"
	"io"
	"strings"
)

// ci lists environment variables that identify a CI system. Their presence
// refuses a run.
var ci = []string{
	"GITHUB_ACTIONS", "CI", "BUILDKITE", "GITLAB_CI", "JENKINS_URL", "CIRCLECI", "TRAVIS", "TEAMCITY_VERSION",
	"BITBUCKET_BUILD_NUMBER", "TF_BUILD", "DRONE", "CODEBUILD_BUILD_ID", "APPVEYOR",
	"SEMAPHORE", "BUDDY", "WOODPECKER", "HARNESS_BUILD_ID", "CF_BUILD_ID",
}

// Request describes one attempt to start a run.
type Request struct {
	Command  string
	StdinTTY bool
	Getenv   func(string) string
	// Preflight is printed before the confirmation prompt.
	Preflight string
	In        io.Reader
	Out       io.Writer
}

// AuthorizeLocal applies the policy and prompts for the typed confirmation.
func AuthorizeLocal(r Request) error {
	for _, k := range ci {
		if r.Getenv(k) != "" {
			return fmt.Errorf("refusing %q: %s is set. A run starts a coding tool on that tool's own login, by hand, on a developer machine, never in CI", r.Command, k)
		}
	}
	if !r.StdinTTY {
		// A script or an agent's shell has no terminal: a run needs a person
		// to type yes.
		return errors.New("stdin is not a terminal: a run needs you to type yes on a terminal")
	}
	fmt.Fprintln(r.Out, r.Preflight)
	fmt.Fprint(r.Out, "\nThis starts the coding tool with your login for every run above. Type yes to continue: ")
	line, _ := bufio.NewReader(r.In).ReadString('\n')
	if strings.TrimSpace(line) != "yes" {
		return errors.New("not confirmed; nothing was run")
	}
	return nil
}
