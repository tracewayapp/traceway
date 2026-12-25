package controllers

import (
	"database/sql"
	"errors"
	"fmt"
	"github.com/tracewayapp/traceway/backend/v2/app/config"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
	"github.com/tracewayapp/traceway/backend/v2/app/services"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
	"net/http"
	"strconv"
	"strings"
	"time"

	"github.com/gin-gonic/gin"
)

type invitationController struct{}

const maxMembersPerOrg = 10
const invitationExpiryDays = 7

func (c *invitationController) InviteUser(ctx *gin.Context) {
	tx := db.GetTx(ctx)
	organizationId := middleware.GetOrganizationId(ctx)
	userId := middleware.GetUserId(ctx)

	var request models.InviteUserRequest
	if err := ctx.ShouldBindJSON(&request); err != nil {
		middleware.RejectBindError(ctx, err, "Invalid request body")
		return
	}

	isMember, err := transactional.OrganizationRepository.IsUserMemberByEmail(tx, organizationId, request.Email)
	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to check membership: %w", err))
		return
	}
	if isMember {
		ctx.JSON(http.StatusConflict, gin.H{"error": "User is already a member of this organization"})
		return
	}

	hasPending, err := transactional.InvitationRepository.HasPendingInvitation(tx, request.Email, organizationId)
	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to check pending invitations: %w", err))
		return
	}
	if hasPending {
		ctx.JSON(http.StatusConflict, gin.H{"error": "User already has a pending invitation"})
		return
	}

	memberCount, err := transactional.OrganizationRepository.CountMembers(tx, organizationId)
	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to count members: %w", err))
		return
	}

	invitations, err := transactional.InvitationRepository.FindByOrganization(tx, organizationId)
	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to count invitations: %w", err))
		return
	}

	totalCount := memberCount + len(invitations)
	if totalCount >= maxMembersPerOrg {
		ctx.JSON(http.StatusConflict, gin.H{"error": "Organization has reached the maximum number of members"})
		return
	}

	if MemberLimitHook != nil {
		if err := MemberLimitHook(tx, organizationId); err != nil {
			var limitErr *LimitExceededError
			if errors.As(err, &limitErr) {
				ctx.JSON(http.StatusUnprocessableEntity, gin.H{"error": limitErr.Message})
				return
			}
			ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("member limit hook failed: %w", err))
			return
		}
	}

	inviter, err := transactional.UserRepository.FindById(tx, userId)
	if err != nil || inviter == nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to get inviter info: %w", err))
		return
	}

	org, err := transactional.OrganizationRepository.FindById(tx, organizationId)
	if err != nil || org == nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to get organization info: %w", err))
		return
	}

	expiresAt := time.Now().UTC().AddDate(0, 0, invitationExpiryDays)
	invitation, err := transactional.InvitationRepository.Create(tx, organizationId, request.Email, request.Role, userId, expiresAt)
	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to create invitation: %w", err))
		return
	}

	go func() {
		if err := services.EmailService.SendInvitation(request.Email, inviter.Name, org.Name, invitation.Token); err != nil {
			traceway.CaptureException(fmt.Errorf("failed to send invitation email to %s: %w", request.Email, err))
		}
	}()

	ctx.JSON(http.StatusCreated, gin.H{"message": "Invitation sent"})
}

func (c *invitationController) ListInvitations(ctx *gin.Context) {
	organizationId := middleware.GetOrganizationId(ctx)

	invitations, err := db.ExecuteTransactionContext(ctx, func(tx *sql.Tx) ([]*models.InvitationWithInviter, error) {
		return transactional.InvitationRepository.FindByOrganization(tx, organizationId)
	})

	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to load invitations: %w", err))
		return
	}

	ctx.JSON(http.StatusOK, invitations)
}

func (c *invitationController) RevokeInvitation(ctx *gin.Context) {
	tx := db.GetTx(ctx)
	organizationId := middleware.GetOrganizationId(ctx)

	invitationId, err := strconv.Atoi(ctx.Param("id"))
	if err != nil {
		ctx.JSON(http.StatusBadRequest, gin.H{"error": "Invalid invitation ID"})
		return
	}

	invitation, err := transactional.InvitationRepository.FindById(tx, invitationId)
	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to find invitation: %w", err))
		return
	}
	if invitation == nil {
		ctx.JSON(http.StatusNotFound, gin.H{"error": "Invitation not found"})
		return
	}
	if invitation.OrganizationId != organizationId {
		ctx.JSON(http.StatusForbidden, gin.H{"error": "Access denied"})
		return
	}

	deleted, err := transactional.InvitationRepository.DeletePending(tx, invitationId)
	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to revoke invitation: %w", err))
		return
	}
	if !deleted {
		ctx.JSON(http.StatusConflict, gin.H{"error": "The invitation has already been accepted. Remove the member instead."})
		return
	}

	ctx.JSON(http.StatusOK, gin.H{"message": "Invitation revoked"})
}

func (c *invitationController) GetInvitationInfo(ctx *gin.Context) {
	token := ctx.Param("token")

	type invitationInfo struct {
		Invitation *models.Invitation
		Org        *models.Organization
		Inviter    *models.User
		UserExists bool
	}

	data, err := db.ExecuteTransactionContext(ctx, func(tx *sql.Tx) (*invitationInfo, error) {
		invitation, err := transactional.InvitationRepository.FindByToken(tx, token)
		if err != nil {
			return nil, err
		}
		if invitation == nil {
			return nil, nil
		}

		org, err := transactional.OrganizationRepository.FindById(tx, invitation.OrganizationId)
		if err != nil {
			return nil, err
		}

		inviter, err := transactional.UserRepository.FindById(tx, invitation.InvitedBy)
		if err != nil {
			return nil, err
		}

		userExists, err := transactional.UserRepository.EmailExists(tx, invitation.Email)
		if err != nil {
			return nil, err
		}

		return &invitationInfo{
			Invitation: invitation,
			Org:        org,
			Inviter:    inviter,
			UserExists: userExists,
		}, nil
	})

	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to load invitation: %w", err))
		return
	}

	if data == nil || data.Invitation == nil {
		ctx.JSON(http.StatusNotFound, gin.H{"error": "Invitation not found"})
		return
	}

	if data.Invitation.Status != "pending" {
		ctx.JSON(http.StatusGone, gin.H{"error": "Invitation has already been used or expired"})
		return
	}

	if time.Now().After(data.Invitation.ExpiresAt) {
		ctx.JSON(http.StatusGone, gin.H{"error": "Invitation has expired"})
		return
	}

	ctx.JSON(http.StatusOK, &models.InvitationInfoResponse{
		Email:            data.Invitation.Email,
		OrganizationName: data.Org.Name,
		InviterName:      data.Inviter.Name,
		ExistsAsUser:     data.UserExists,
		Role:             data.Invitation.Role,
	})
}

func (c *invitationController) AcceptInvitation(ctx *gin.Context) {
	tx := db.GetTx(ctx)
	token := ctx.Param("token")

	var request models.AcceptInvitationRequest
	if err := ctx.ShouldBindJSON(&request); err != nil {
		middleware.RejectBindError(ctx, err, "Invalid request body")
		return
	}

	invitation, err := transactional.InvitationRepository.FindByToken(tx, token)
	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to load invitation: %w", err))
		return
	}
	if invitation == nil {
		ctx.JSON(http.StatusNotFound, gin.H{"error": "Invitation not found"})
		return
	}

	if invitation.Status != "pending" {
		ctx.JSON(http.StatusGone, gin.H{"error": "Invitation has already been used or expired"})
		return
	}

	if time.Now().After(invitation.ExpiresAt) {
		ctx.JSON(http.StatusGone, gin.H{"error": "Invitation has expired"})
		return
	}

	existingUser, err := transactional.UserRepository.FindByEmail(tx, invitation.Email)
	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to check user: %w", err))
		return
	}
	if existingUser != nil {
		ctx.JSON(http.StatusConflict, gin.H{"error": "User already exists. Please log in and accept the invitation."})
		return
	}

	hashedPassword, err := services.HashPassword(request.Password)
	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to process password: %w", err))
		return
	}

	user, err := transactional.UserRepository.Create(tx, invitation.Email, request.Name, hashedPassword)
	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to create user: %w", err))
		return
	}

	// The token reached this address, which proves the new account's email.
	if err := transactional.UserRepository.MarkEmailVerified(tx, user.Id, invitation.Email); err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to record the verified email: %w", err))
		return
	}

	if !joinInvitedOrganization(ctx, tx, invitation, user.Id) {
		return
	}

	jwtToken, err := services.GenerateToken(user.Id, user.Email)
	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to generate token: %w", err))
		return
	}

	projects, err := transactional.ProjectRepository.FindAllWithBackendUrlByUserId(tx, user.Id)
	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to load projects: %w", err))
		return
	}

	withInstanceUrl(ctx, projects...)
	ctx.JSON(http.StatusCreated, &models.LoginResponse{
		Token:    jwtToken,
		User:     user.ToResponse(),
		Projects: projects,
	})
}

func (c *invitationController) AcceptExistingUser(ctx *gin.Context) {
	tx := db.GetTx(ctx)
	token := ctx.Param("token")
	userId := middleware.GetUserId(ctx)
	userEmail := middleware.GetUserEmail(ctx)

	invitation, err := transactional.InvitationRepository.FindByToken(tx, token)
	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to load invitation: %w", err))
		return
	}
	if invitation == nil {
		ctx.JSON(http.StatusNotFound, gin.H{"error": "Invitation not found"})
		return
	}

	if invitation.Status != "pending" {
		ctx.JSON(http.StatusGone, gin.H{"error": "Invitation has already been used or expired"})
		return
	}

	if time.Now().After(invitation.ExpiresAt) {
		ctx.JSON(http.StatusGone, gin.H{"error": "Invitation has expired"})
		return
	}

	if userEmail != invitation.Email {
		ctx.JSON(http.StatusForbidden, gin.H{"error": "This invitation was sent to a different email address. Please log in before trying to Accept the invitation."})
		return
	}

	// The token joins this account to the organization but proves nothing about
	// the account's other credentials, so it does not mark the email verified.
	if !joinInvitedOrganization(ctx, tx, invitation, userId) {
		return
	}

	projects, err := transactional.ProjectRepository.FindAllWithBackendUrlByUserId(tx, userId)
	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to load projects: %w", err))
		return
	}

	withInstanceUrl(ctx, projects...)
	ctx.JSON(http.StatusOK, gin.H{
		"message":  "You have joined the organization",
		"projects": projects,
	})
}

func joinInvitedOrganization(ctx *gin.Context, tx *sql.Tx, invitation *models.Invitation, userId int) bool {
	isMember, err := transactional.OrganizationRepository.IsUserMember(tx, invitation.OrganizationId, userId)
	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to check membership: %w", err))
		return false
	}
	if isMember {
		ctx.JSON(http.StatusConflict, gin.H{"error": "You are already a member of this organization"})
		return false
	}

	_, err = transactional.OrganizationRepository.AddUser(tx, invitation.OrganizationId, userId, invitation.Role)
	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to add you to organization: %w", err))
		return false
	}

	// The membership is only kept when this request is the one that moved the
	// invitation out of pending: a concurrent revoke or accept that won makes
	// this a 410, and the non-2xx status rolls the membership back.
	accepted, err := transactional.InvitationRepository.MarkAccepted(tx, invitation.Id)
	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to update invitation: %w", err))
		return false
	}
	if !accepted {
		ctx.JSON(http.StatusGone, gin.H{"error": "Invitation has already been used or revoked"})
		return false
	}
	return true
}

// invitationEmailVerified decides whether an account may see and accept the
// invitations addressed to its email without the emailed token. Only a recorded
// proof counts: an account created from an invitation link, or an SSO login to
// a passwordless account whose provider vouched for the address. Registration
// never confirms the address, a provider login alone does not either (an OIDC
// provider can return an address nobody verified), and a password reset or a
// link accepted while signed in cannot vouch for credentials the account
// already had.
func invitationEmailVerified(user *models.User) bool {
	return user.EmailVerifiedAt != nil
}

// canCreateOrganization mirrors the checks of the organization-creating
// endpoints: self-hosted allows a single organization.
func canCreateOrganization(tx *sql.Tx) (bool, error) {
	if config.Config.CloudMode == "true" {
		return true, nil
	}
	hasOrg, err := transactional.OrganizationRepository.HasOrganizations(tx)
	return !hasOrg, err
}

func pendingInvitationsFor(tx *sql.Tx, email string) ([]*models.PendingInvitation, error) {
	invitations, err := transactional.InvitationRepository.FindPendingByEmail(tx, email)
	if err != nil {
		return nil, err
	}
	now := time.Now()
	pending := make([]*models.PendingInvitation, 0, len(invitations))
	for _, invitation := range invitations {
		if now.Before(invitation.ExpiresAt) {
			pending = append(pending, invitation)
		}
	}
	return pending, nil
}

// ListMine lists the invitations waiting for the signed-in user, so someone who
// signs in instead of following the emailed link can still join the
// organization that invited them.
func (c *invitationController) ListMine(ctx *gin.Context) {
	tx := db.GetTx(ctx)

	user, err := transactional.UserRepository.FindById(tx, middleware.GetUserId(ctx))
	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to load user: %w", err))
		return
	}
	if user == nil {
		ctx.AbortWithStatus(http.StatusUnauthorized)
		return
	}
	canCreate, err := canCreateOrganization(tx)
	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to count organizations: %w", err))
		return
	}

	invitations := []*models.PendingInvitation{}
	if invitationEmailVerified(user) {
		invitations, err = pendingInvitationsFor(tx, user.Email)
		if err != nil {
			ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to load invitations: %w", err))
			return
		}
	}
	ctx.JSON(http.StatusOK, gin.H{
		"invitations":           invitations,
		"canCreateOrganization": canCreate,
	})
}

func (c *invitationController) AcceptMine(ctx *gin.Context) {
	tx := db.GetTx(ctx)
	userId := middleware.GetUserId(ctx)

	invitationId, err := strconv.Atoi(ctx.Param("id"))
	if err != nil {
		ctx.JSON(http.StatusBadRequest, gin.H{"error": "Invalid invitation ID"})
		return
	}

	user, err := transactional.UserRepository.FindById(tx, userId)
	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to load user: %w", err))
		return
	}
	if user == nil {
		ctx.AbortWithStatus(http.StatusUnauthorized)
		return
	}

	invitation, err := transactional.InvitationRepository.FindById(tx, invitationId)
	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to load invitation: %w", err))
		return
	}
	if invitation == nil || !strings.EqualFold(invitation.Email, user.Email) || !invitationEmailVerified(user) {
		ctx.JSON(http.StatusNotFound, gin.H{"error": "Invitation not found"})
		return
	}

	if invitation.Status != "pending" {
		ctx.JSON(http.StatusGone, gin.H{"error": "Invitation has already been used or expired"})
		return
	}
	if time.Now().After(invitation.ExpiresAt) {
		ctx.JSON(http.StatusGone, gin.H{"error": "Invitation has expired"})
		return
	}

	if !joinInvitedOrganization(ctx, tx, invitation, userId) {
		return
	}

	projects, err := transactional.ProjectRepository.FindAllWithBackendUrlByUserId(tx, userId)
	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to load projects: %w", err))
		return
	}
	organizations, err := transactional.OrganizationRepository.FindByUserIdWithRoles(tx, userId)
	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to load organizations: %w", err))
		return
	}

	withInstanceUrl(ctx, projects...)
	ctx.JSON(http.StatusOK, gin.H{
		"organizationId": invitation.OrganizationId,
		"organizations":  organizations,
		"projects":       projects,
	})
}

var InvitationController = invitationController{}
