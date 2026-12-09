package controllers

import (
	"database/sql"
	"fmt"
	"github.com/tracewayapp/traceway/backend/v2/app/config"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/middleware"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
	"github.com/tracewayapp/traceway/backend/v2/app/services"
	"github.com/tracewayapp/traceway/backend/v2/app/traceway"
	"net/http"
	"time"

	"github.com/gin-gonic/gin"
	"github.com/google/uuid"
)

type passwordResetController struct{}

const resetTokenExpiry = 1 * time.Hour
const resetRateLimitPeriod = 1 * time.Hour

func (c *passwordResetController) ForgotPassword(ctx *gin.Context) {
	if config.Config.PasswordLoginDisabled() {
		ctx.JSON(http.StatusForbidden, gin.H{"error": passwordLoginDisabledMessage})
		return
	}

	tx := db.GetTx(ctx)

	var request models.ForgotPasswordRequest
	if err := ctx.ShouldBindJSON(&request); err != nil {
		middleware.RejectBindError(ctx, err, "Invalid request body")
		return
	}

	user, err := transactional.UserRepository.FindByEmail(tx, request.Email)
	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to find user: %w", err))
		return
	}

	if user == nil {
		ctx.JSON(http.StatusOK, gin.H{"message": "If an account exists with this email, a password reset link will be sent to it."})
		return
	}

	if user.PasswordResetRequestedAt != nil && time.Since(*user.PasswordResetRequestedAt) < resetRateLimitPeriod {
		ctx.JSON(http.StatusOK, gin.H{"message": "If an account exists with this email, a password reset link will be sent to it."})
		return
	}

	token := uuid.New().String()
	expiresAt := time.Now().Add(resetTokenExpiry)

	err = transactional.UserRepository.SetPasswordResetToken(tx, user.Id, token, expiresAt)
	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to set reset token: %w", err))
		return
	}

	go func() {
		if err := services.EmailService.SendPasswordReset(user.Email, token); err != nil {
			traceway.CaptureException(fmt.Errorf("failed to send password reset email to %s: %w", user.Email, err))
		}
	}()

	ctx.JSON(http.StatusOK, gin.H{"message": "If an account exists with this email, a password reset link will be sent to it."})
}

func (c *passwordResetController) ValidateToken(ctx *gin.Context) {
	if config.Config.PasswordLoginDisabled() {
		ctx.JSON(http.StatusForbidden, gin.H{"error": passwordLoginDisabledMessage})
		return
	}

	token := ctx.Param("token")

	user, err := db.ExecuteTransactionContext(ctx, func(tx *sql.Tx) (*models.User, error) {
		return transactional.UserRepository.FindByPasswordResetToken(tx, token)
	})

	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to validate token: %w", err))
		return
	}

	if user == nil {
		ctx.JSON(http.StatusOK, &models.PasswordResetTokenInfo{Valid: false})
		return
	}

	if user.PasswordResetExpiresAt == nil || time.Now().After(*user.PasswordResetExpiresAt) {
		ctx.JSON(http.StatusOK, &models.PasswordResetTokenInfo{Valid: false})
		return
	}

	ctx.JSON(http.StatusOK, &models.PasswordResetTokenInfo{
		Valid: true,
		Email: user.Email,
	})
}

func (c *passwordResetController) ResetPassword(ctx *gin.Context) {
	if config.Config.PasswordLoginDisabled() {
		ctx.JSON(http.StatusForbidden, gin.H{"error": passwordLoginDisabledMessage})
		return
	}

	tx := db.GetTx(ctx)
	token := ctx.Param("token")

	var request models.ResetPasswordRequest
	if err := ctx.ShouldBindJSON(&request); err != nil {
		middleware.RejectBindError(ctx, err, "Invalid request body")
		return
	}

	user, err := transactional.UserRepository.FindByPasswordResetToken(tx, token)
	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to find user: %w", err))
		return
	}

	if user == nil {
		ctx.JSON(http.StatusBadRequest, gin.H{"error": "Invalid or expired reset token"})
		return
	}

	if user.PasswordResetExpiresAt == nil || time.Now().After(*user.PasswordResetExpiresAt) {
		ctx.JSON(http.StatusBadRequest, gin.H{"error": "Invalid or expired reset token"})
		return
	}

	hashedPassword, err := services.HashPassword(request.Password)
	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to hash password: %w", err))
		return
	}

	err = transactional.UserRepository.UpdatePassword(tx, user.Id, hashedPassword)
	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to update password: %w", err))
		return
	}

	err = transactional.UserRepository.ClearPasswordResetToken(tx, user.Id)
	if err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to clear reset token: %w", err))
		return
	}

	// The reset link was mailed to this address.
	if err := transactional.UserRepository.MarkEmailVerified(tx, user.Id, user.Email); err != nil {
		ctx.AbortWithError(http.StatusInternalServerError, traceway.NewStackTraceErrorf("Failed to record the verified email: %w", err))
		return
	}

	ctx.JSON(http.StatusOK, gin.H{"message": "Password has been reset successfully"})
}

var PasswordResetController = passwordResetController{}
