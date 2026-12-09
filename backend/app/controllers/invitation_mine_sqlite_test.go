//go:build !telemetry_ch && !transactional_pg && !telemetry_duckdb

package controllers

import (
	"database/sql"
	"encoding/json"
	"strconv"
	"testing"
	"time"

	"github.com/gin-gonic/gin"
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

func (f invitationFixture) oauthUser(t *testing.T, email string) int {
	t.Helper()
	user, err := transactional.UserRepository.CreateOAuth(f.tx, email, "Invitee", "google", "google-"+email, "")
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

func listMyInvitations(t *testing.T, tx *sql.Tx, userId int) []models.PendingInvitation {
	t.Helper()
	c, recorder := newControllerTestContext(t, tx, userId, "GET", "/me/invitations", "")
	InvitationController.ListMine(c)
	if recorder.Code != 200 {
		t.Fatalf("expected 200, got %d (%s)", recorder.Code, recorder.Body.String())
	}
	var invitations []models.PendingInvitation
	if err := json.Unmarshal(recorder.Body.Bytes(), &invitations); err != nil {
		t.Fatalf("decode %q: %v", recorder.Body.String(), err)
	}
	return invitations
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

func TestListMyInvitationsShowsOnlyUsablePendingOnes(t *testing.T) {
	setCloudMode(t, false)
	f := newInvitationFixture(t)
	userId := f.passwordUser(t, "invitee@example.com")

	want := f.invite(t, "Invitee@Example.com", time.Now().Add(24*time.Hour))
	f.invite(t, "invitee@example.com", time.Now().Add(-time.Hour))
	f.invite(t, "someone-else@example.com", time.Now().Add(24*time.Hour))

	invitations := listMyInvitations(t, f.tx, userId)
	if len(invitations) != 1 {
		t.Fatalf("expected 1 invitation, got %+v", invitations)
	}
	got := invitations[0]
	if got.Id != want.Id || got.OrganizationName != "Acme" || got.InviterName != "Test User" || got.Role != "user" {
		t.Errorf("unexpected invitation: %+v", got)
	}
}

func TestAcceptMyInvitationJoinsTheOrganization(t *testing.T) {
	setCloudMode(t, true)
	f := newInvitationFixture(t)
	userId := f.oauthUser(t, "invitee@example.com")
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
	if left := listMyInvitations(t, f.tx, userId); len(left) != 0 {
		t.Errorf("accepted invitation still listed: %+v", left)
	}

	status, _ = acceptMyInvitation(t, f.tx, userId, invitation.Id)
	if status != 410 {
		t.Errorf("expected 410 accepting twice, got %d", status)
	}
}

func TestAcceptMyInvitationRefusesAnotherAddress(t *testing.T) {
	setCloudMode(t, false)
	f := newInvitationFixture(t)
	userId := f.passwordUser(t, "invitee@example.com")
	invitation := f.invite(t, "someone-else@example.com", time.Now().Add(24*time.Hour))

	if status, _ := acceptMyInvitation(t, f.tx, userId, invitation.Id); status != 404 {
		t.Fatalf("expected 404, got %d", status)
	}
}

func TestCloudPasswordAccountMustUseTheEmailedLink(t *testing.T) {
	setCloudMode(t, true)
	f := newInvitationFixture(t)
	userId := f.passwordUser(t, "invitee@example.com")
	invitation := f.invite(t, "invitee@example.com", time.Now().Add(24*time.Hour))

	if invitations := listMyInvitations(t, f.tx, userId); len(invitations) != 0 {
		t.Errorf("expected no invitations for an unconfirmed address, got %+v", invitations)
	}
	if status, _ := acceptMyInvitation(t, f.tx, userId, invitation.Id); status != 404 {
		t.Errorf("expected 404, got %d", status)
	}
}
