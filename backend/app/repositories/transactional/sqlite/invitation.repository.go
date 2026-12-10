//go:build !transactional_pg

package sqlite

import (
	"database/sql"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"

	"github.com/google/uuid"
	"github.com/tracewayapp/lit/v2"
)

type invitationRepository struct{}

func (r *invitationRepository) Create(tx *sql.Tx, organizationId int, email string, role string, invitedBy int, expiresAt time.Time) (*models.Invitation, error) {
	token := uuid.New().String()

	invitation := &models.Invitation{
		OrganizationId: organizationId,
		Email:          email,
		Role:           role,
		Token:          token,
		InvitedBy:      invitedBy,
		Status:         "pending",
		ExpiresAt:      expiresAt,
		CreatedAt:      time.Now().UTC(),
	}

	id, err := lit.Insert(tx, invitation)
	if err != nil {
		return nil, err
	}
	invitation.Id = id

	return invitation, nil
}

func (r *invitationRepository) FindByToken(tx *sql.Tx, token string) (*models.Invitation, error) {
	return lit.SelectSingleNamed[models.Invitation](
		tx,
		`SELECT id, organization_id, email, role, token, invited_by, status, expires_at, accepted_at, created_at
		FROM invitations
		WHERE token = :token`,
		lit.P{"token": token},
	)
}

func (r *invitationRepository) FindByOrganization(tx *sql.Tx, organizationId int) ([]*models.InvitationWithInviter, error) {
	return lit.SelectNamed[models.InvitationWithInviter](
		tx,
		`SELECT i.id, i.organization_id, i.email, i.role, i.invited_by, u.name as inviter_name, i.status, i.expires_at, i.accepted_at, i.created_at
		FROM invitations i
		JOIN users u ON i.invited_by = u.id
		WHERE i.organization_id = :org_id AND i.status = 'pending'
		ORDER BY i.created_at DESC`,
		lit.P{"org_id": organizationId},
	)
}

// MarkAccepted moves a pending invitation to accepted and reports whether it
// did. A revoke or a second accept that got there first leaves no pending row,
// so the caller must refuse the join instead of granting a membership for an
// invitation that no longer exists.
func (r *invitationRepository) MarkAccepted(tx *sql.Tx, id int) (bool, error) {
	q, a, err := lit.ParseNamedQuery(
		db.Driver,
		"UPDATE invitations SET status = 'accepted', accepted_at = :now WHERE id = :id AND status = 'pending'",
		lit.P{"now": time.Now().UTC(), "id": id},
	)
	if err != nil {
		return false, err
	}
	res, err := tx.Exec(q, a...)
	if err != nil {
		return false, err
	}
	n, err := res.RowsAffected()
	return n == 1, err
}

// DeletePending revokes an invitation only while nobody has accepted it, so an
// admin is told when the invitation already granted a membership.
func (r *invitationRepository) DeletePending(tx *sql.Tx, id int) (bool, error) {
	q, a, err := lit.ParseNamedQuery(
		db.Driver,
		"DELETE FROM invitations WHERE id = :id AND status = 'pending'",
		lit.P{"id": id},
	)
	if err != nil {
		return false, err
	}
	res, err := tx.Exec(q, a...)
	if err != nil {
		return false, err
	}
	n, err := res.RowsAffected()
	return n == 1, err
}

func (r *invitationRepository) HasPendingInvitation(tx *sql.Tx, email string, organizationId int) (bool, error) {
	invitation, err := lit.SelectSingleNamed[models.Invitation](
		tx,
		`SELECT id, organization_id, email, role, token, invited_by, status, expires_at, accepted_at, created_at
		FROM invitations
		WHERE email = :email AND organization_id = :org_id AND status = 'pending'`,
		lit.P{"email": email, "org_id": organizationId},
	)
	if err != nil {
		return false, err
	}
	return invitation != nil, nil
}

func (r *invitationRepository) FindById(tx *sql.Tx, id int) (*models.Invitation, error) {
	return lit.SelectSingleNamed[models.Invitation](
		tx,
		`SELECT id, organization_id, email, role, token, invited_by, status, expires_at, accepted_at, created_at
		FROM invitations
		WHERE id = :id`,
		lit.P{"id": id},
	)
}

// FindPendingByEmail leaves expiry to the caller: expires_at is TEXT on SQLite
// and a timestamp on PostgreSQL, so a bound time does not compare alike on both.
func (r *invitationRepository) FindPendingByEmail(tx *sql.Tx, email string) ([]*models.PendingInvitation, error) {
	return lit.SelectNamed[models.PendingInvitation](
		tx,
		`SELECT i.id, i.organization_id, o.name as organization_name, u.name as inviter_name, i.role, i.expires_at, i.created_at
		FROM invitations i
		JOIN organizations o ON i.organization_id = o.id
		JOIN users u ON i.invited_by = u.id
		WHERE LOWER(i.email) = LOWER(:email) AND i.status = 'pending'
		ORDER BY i.created_at DESC`,
		lit.P{"email": email},
	)
}

var InvitationRepository = invitationRepository{}
