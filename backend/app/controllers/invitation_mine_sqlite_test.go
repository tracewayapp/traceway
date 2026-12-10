//go:build !telemetry_ch && !transactional_pg && !telemetry_duckdb

package controllers

import (
	"database/sql"
	"encoding/json"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/markbates/goth"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
)

type invitationFixture struct {
	tx      *sql.Tx
	inviter int
	orgId   int
}

func newInvitationFixture(t *testing.T) invitationFixture {
	t.Helper()
	tx, inviter := newOrgTestUser(t, "admin@example.com")
	org, err := transactional.OrganizationRepository.Create(tx, "Acme", "UTC")
	if err != nil {
		t.Fatalf("create org: %v", err)
	}
	if _, err := transactional.OrganizationRepository.AddUser(tx, org.Id, inviter, "owner"); err != nil {
		t.Fatalf("add owner: %v", err)
	}
	return invitationFixture{tx: tx, inviter: inviter, orgId: org.Id}
}

func (f invitationFixture) invite(t *testing.T, email string, expiresAt time.Time) *models.Invitation {
	t.Helper()
	invitation, err := transactional.InvitationRepository.Create(f.tx, f.orgId, email, "user", f.inviter, expiresAt)
	if err != nil {
		t.Fatalf("create invitation: %v", err)
	}
	return invitation
}

// verifiedUser is an account whose address was proved, the way a provider that
// vouches for it, an invitation link or a password reset link records it.
func (f invitationFixture) verifiedUser(t *testing.T, email string) int {
	t.Helper()
	userId := f.passwordUser(t, email)
	if err := transactional.UserRepository.MarkEmailVerified(f.tx, userId, email); err != nil {
		t.Fatalf("mark verified: %v", err)
	}
	return userId
}

func (f invitationFixture) oauthUser(t *testing.T, email string) int {
	t.Helper()
	user, err := transactional.UserRepository.CreateOAuth(f.tx, email, "Invitee", "oidc", "oidc-"+email, "")
	if err != nil {
		t.Fatalf("create oauth user: %v", err)
	}
	return user.Id
}

func (f invitationFixture) passwordUser(t *testing.T, email string) int {
	t.Helper()
	user, err := transactional.UserRepository.Create(f.tx, email, "Invitee", "hashed-password")
	if err != nil {
		t.Fatalf("create user: %v", err)
	}
	return user.Id
}

type myInvitations struct {
	Invitations           []models.PendingInvitation `json:"invitations"`
	CanCreateOrganization bool                       `json:"canCreateOrganization"`
}

func listMyInvitations(t *testing.T, tx *sql.Tx, userId int) myInvitations {
	t.Helper()
	c, recorder := newControllerTestContext(t, tx, userId, "GET", "/me/invitations", "")
	InvitationController.ListMine(c)
	if recorder.Code != 200 {
		t.Fatalf("expected 200, got %d (%s)", recorder.Code, recorder.Body.String())
	}
	var mine myInvitations
	if err := json.Unmarshal(recorder.Body.Bytes(), &mine); err != nil {
		t.Fatalf("decode %q: %v", recorder.Body.String(), err)
	}
	return mine
}

func acceptMyInvitation(t *testing.T, tx *sql.Tx, userId, invitationId int) (int, map[string]any) {
	t.Helper()
	id := strconv.Itoa(invitationId)
	c, recorder := newControllerTestContext(t, tx, userId, "POST", "/me/invitations/"+id+"/accept", "")
	c.Params = gin.Params{{Key: "id", Value: id}}
	InvitationController.AcceptMine(c)
	var payload map[string]any
	if recorder.Body.Len() > 0 {
		if err := json.Unmarshal(recorder.Body.Bytes(), &payload); err != nil {
			t.Fatalf("decode %q: %v", recorder.Body.String(), err)
		}
	}
	return recorder.Code, payload
}

func revokeInvitation(t *testing.T, f invitationFixture, invitationId int) int {
	t.Helper()
	id := strconv.Itoa(invitationId)
	c, recorder := newControllerTestContext(t, f.tx, f.inviter, "DELETE", "/organizations/x/invitations/"+id, "")
	c.Params = gin.Params{{Key: "id", Value: id}}
	c.Set(middleware.OrganizationIdContextKey, f.orgId)
	InvitationController.RevokeInvitation(c)
	return recorder.Code
}

func TestListMyInvitationsShowsOnlyUsablePendingOnes(t *testing.T) {
	setCloudMode(t, false)
	f := newInvitationFixture(t)
	userId := f.verifiedUser(t, "invitee@example.com")

	want := f.invite(t, "Invitee@Example.com", time.Now().Add(24*time.Hour))
	f.invite(t, "invitee@example.com", time.Now().Add(-time.Hour))
	f.invite(t, "someone-else@example.com", time.Now().Add(24*time.Hour))

	mine := listMyInvitations(t, f.tx, userId)
	if len(mine.Invitations) != 1 {
		t.Fatalf("expected 1 invitation, got %+v", mine.Invitations)
	}
	got := mine.Invitations[0]
	if got.Id != want.Id || got.OrganizationName != "Acme" || got.InviterName != "Test User" || got.Role != "user" {
		t.Errorf("unexpected invitation: %+v", got)
	}
	if mine.CanCreateOrganization {
		t.Error("self-hosted with an organization must not offer creating another")
	}
}

func TestCloudOffersCreatingAnOrganization(t *testing.T) {
	setCloudMode(t, true)
	f := newInvitationFixture(t)
	userId := f.verifiedUser(t, "invitee@example.com")

	if !listMyInvitations(t, f.tx, userId).CanCreateOrganization {
		t.Error("cloud must offer creating an organization")
	}
}

func TestAcceptMyInvitationJoinsTheOrganization(t *testing.T) {
	setCloudMode(t, true)
	f := newInvitationFixture(t)
	userId := f.verifiedUser(t, "invitee@example.com")
	invitation := f.invite(t, "invitee@example.com", time.Now().Add(24*time.Hour))

	status, payload := acceptMyInvitation(t, f.tx, userId, invitation.Id)
	if status != 200 {
		t.Fatalf("expected 200, got %d (%v)", status, payload)
	}
	if orgs, _ := payload["organizations"].([]any); len(orgs) != 1 {
		t.Errorf("expected the joined organization in the response, got %v", payload["organizations"])
	}

	role, err := transactional.OrganizationRepository.GetUserRole(f.tx, f.orgId, userId)
	if err != nil {
		t.Fatalf("get role: %v", err)
	}
	if role != "user" {
		t.Errorf("expected role user, got %q", role)
	}
	if left := listMyInvitations(t, f.tx, userId).Invitations; len(left) != 0 {
		t.Errorf("accepted invitation still listed: %+v", left)
	}

	status, _ = acceptMyInvitation(t, f.tx, userId, invitation.Id)
	if status != 410 {
		t.Errorf("expected 410 accepting twice, got %d", status)
	}
	if status := revokeInvitation(t, f, invitation.Id); status != 409 {
		t.Errorf("expected 409 revoking an accepted invitation, got %d", status)
	}
}

func TestAcceptMyInvitationRefusesAnotherAddress(t *testing.T) {
	setCloudMode(t, false)
	f := newInvitationFixture(t)
	userId := f.verifiedUser(t, "invitee@example.com")
	invitation := f.invite(t, "someone-else@example.com", time.Now().Add(24*time.Hour))

	if status, _ := acceptMyInvitation(t, f.tx, userId, invitation.Id); status != 404 {
		t.Fatalf("expected 404, got %d", status)
	}
}

// Neither registering an address nor signing in through a provider that does
// not vouch for it (an OIDC login without email_verified) proves the address.
func TestUnverifiedAccountsMustUseTheEmailedLink(t *testing.T) {
	for _, cloud := range []bool{false, true} {
		setCloudMode(t, cloud)
		f := newInvitationFixture(t)
		for _, userId := range []int{f.passwordUser(t, "invitee@example.com"), f.oauthUser(t, "sso-invitee@example.com")} {
			user, err := transactional.UserRepository.FindById(f.tx, userId)
			if err != nil {
				t.Fatalf("load user: %v", err)
			}
			invitation := f.invite(t, user.Email, time.Now().Add(24*time.Hour))

			if invitations := listMyInvitations(t, f.tx, userId).Invitations; len(invitations) != 0 {
				t.Errorf("cloud=%v %s: expected no invitations for an unconfirmed address, got %+v", cloud, user.Email, invitations)
			}
			if status, _ := acceptMyInvitation(t, f.tx, userId, invitation.Id); status != 404 {
				t.Errorf("cloud=%v %s: expected 404, got %d", cloud, user.Email, status)
			}
		}
	}
}

func TestMarkEmailVerifiedIgnoresAnotherAddress(t *testing.T) {
	f := newInvitationFixture(t)
	userId := f.passwordUser(t, "invitee@example.com")

	if err := transactional.UserRepository.MarkEmailVerified(f.tx, userId, "attacker@example.com"); err != nil {
		t.Fatalf("mark verified: %v", err)
	}
	user, err := transactional.UserRepository.FindById(f.tx, userId)
	if err != nil {
		t.Fatalf("load user: %v", err)
	}
	if user.EmailVerifiedAt != nil {
		t.Error("a proof for another address must not verify the account")
	}

	if err := transactional.UserRepository.MarkEmailVerified(f.tx, userId, "INVITEE@example.com"); err != nil {
		t.Fatalf("mark verified: %v", err)
	}
	user, err = transactional.UserRepository.FindById(f.tx, userId)
	if err != nil {
		t.Fatalf("load user: %v", err)
	}
	if user.EmailVerifiedAt == nil {
		t.Error("a proof for the account's own address must verify it")
	}
}

// A revoke that lands between the accept's read and its write must win: the
// accept answers 410 instead of granting a membership for a revoked invitation.
func TestJoinRefusesAnInvitationRevokedMeanwhile(t *testing.T) {
	setCloudMode(t, true)
	f := newInvitationFixture(t)
	userId := f.verifiedUser(t, "invitee@example.com")
	invitation := f.invite(t, "invitee@example.com", time.Now().Add(24*time.Hour))

	read, err := transactional.InvitationRepository.FindById(f.tx, invitation.Id)
	if err != nil {
		t.Fatalf("load invitation: %v", err)
	}
	if status := revokeInvitation(t, f, invitation.Id); status != 200 {
		t.Fatalf("expected 200 revoking, got %d", status)
	}

	c, recorder := newControllerTestContext(t, f.tx, userId, "POST", "/me/invitations/x/accept", "")
	if joinInvitedOrganization(c, f.tx, read, userId) {
		t.Fatal("join succeeded for a revoked invitation")
	}
	if recorder.Code != 410 {
		t.Errorf("expected 410, got %d", recorder.Code)
	}
}

// A provider vouching for the address proves it only for an account with no
// password: someone who registered the address first keeps their password when
// the owner's SSO login is linked to that account by email.
func TestOAuthLoginProvesEmailOnlyForPasswordlessAccounts(t *testing.T) {
	vouched := map[string]interface{}{"email_verified": true}
	cases := []struct {
		name     string
		provider string
		rawData  map[string]interface{}
		password string
		want     bool
	}{
		{"vouched, no password", "oidc", vouched, "", true},
		{"vouched, password account", "oidc", vouched, "hash", false},
		{"not vouched, no password", "oidc", map[string]interface{}{}, "", false},
		{"github, no password", "github", nil, "", true},
		{"github, password account", "github", nil, "hash", false},
	}
	for _, tc := range cases {
		if got := oauthLoginProvesEmail(tc.provider, tc.rawData, &models.User{Password: tc.password}); got != tc.want {
			t.Errorf("%s: got %v, want %v", tc.name, got, tc.want)
		}
	}
}

// An SSO login whose provider does not vouch for the email must not be linked to
// the account that has that email: it would sign in as that account.
func TestOAuthLinksAnExistingAccountOnlyWhenTheProviderVouches(t *testing.T) {
	setCloudMode(t, false)
	for _, tc := range []struct {
		name    string
		rawData map[string]interface{}
		linked  bool
	}{
		{"no email_verified", map[string]interface{}{}, false},
		{"email_verified false", map[string]interface{}{"email_verified": false}, false},
		{"email_verified true", map[string]interface{}{"email_verified": true}, true},
	} {
		f := newInvitationFixture(t)
		userId := f.passwordUser(t, "owner@example.com")
		c, recorder := newControllerTestContext(t, f.tx, userId, "GET", "/auth/oidc/callback", "")

		user, err := oauthController{}.findOrCreateUser(c, "oidc", goth.User{UserID: "subject-1", Email: "OWNER@example.com", RawData: tc.rawData})
		if tc.linked {
			if err != nil || user == nil || user.Id != userId {
				t.Errorf("%s: expected the login linked to user %d, got %+v, %v", tc.name, userId, user, err)
			}
			continue
		}
		if err == nil || user != nil {
			t.Errorf("%s: expected the link refused, got %+v", tc.name, user)
		}
		if location := recorder.Header().Get("Location"); !strings.Contains(location, "error=oauth_email_unverified") {
			t.Errorf("%s: expected a redirect with oauth_email_unverified, got %q", tc.name, location)
		}
		if linked, err := transactional.UserRepository.FindByOAuth(f.tx, "oidc", "subject-1"); err != nil || linked != nil {
			t.Errorf("%s: the provider identity must not be linked, got %+v, %v", tc.name, linked, err)
		}
	}
}
