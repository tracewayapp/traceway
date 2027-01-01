//go:build !transactional_pg

package sqlite

import (
	"database/sql"
	"errors"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional/shared"
	"time"

	"github.com/tracewayapp/lit/v2"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
)

type refreshTokenRepository struct{}

func (r *refreshTokenRepository) Insert(ex lit.Executor, token, familyId string, userId int, clientId, scope string, expiresAt time.Time) error {
	query, args, err := lit.ParseNamedQuery(
		db.Driver,
		`INSERT INTO refresh_tokens (token_hash, family_id, user_id, client_id, scope, revoked, used, expires_at, created_at)
			VALUES (:hash, :family, :user_id, :client_id, :scope, :revoked, :used, :expires_at, :created_at)`,
		lit.P{
			"hash":       shared.HashAuthToken(token),
			"family":     familyId,
			"user_id":    userId,
			"client_id":  clientId,
			"scope":      scope,
			"revoked":    false,
			"used":       false,
			"expires_at": shared.FormatAuthTime(expiresAt),
			"created_at": shared.FormatAuthTime(time.Now()),
		},
	)
	if err != nil {
		return err
	}
	_, err = ex.Exec(query, args...)
	return err
}

func (r *refreshTokenRepository) FindByToken(ex lit.Executor, token string) (*models.RefreshToken, error) {
	query, args, err := lit.ParseNamedQuery(
		db.Driver,
		"SELECT token_hash, family_id, user_id, client_id, scope, revoked, used, used_at, expires_at, created_at FROM refresh_tokens WHERE token_hash = :hash",
		lit.P{"hash": shared.HashAuthToken(token)},
	)
	if err != nil {
		return nil, err
	}

	var (
		t         models.RefreshToken
		usedAt    sql.NullString
		expiresAt string
		createdAt string
	)
	err = ex.QueryRow(query, args...).Scan(&t.TokenHash, &t.FamilyId, &t.UserId, &t.ClientId, &t.Scope, &t.Revoked, &t.Used, &usedAt, &expiresAt, &createdAt)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}

	if t.UsedAt, err = shared.ParseNullableAuthTime(usedAt); err != nil {
		return nil, err
	}
	if t.ExpiresAt, err = shared.ParseAuthTime(expiresAt); err != nil {
		return nil, err
	}
	if t.CreatedAt, err = shared.ParseAuthTime(createdAt); err != nil {
		return nil, err
	}
	return &t, nil
}

// MarkUsedIfUnused atomically flips the token to used, but only if it is still
// unused and not revoked. The rows-affected result is the concurrency guard: a
// return of 0 means another request already consumed (or revoked) this token,
// which is how RotateRefresh distinguishes a benign concurrent retry from a
// genuine replay of an already-rotated token.
func (r *refreshTokenRepository) MarkUsedIfUnused(ex lit.Executor, token string, usedAt time.Time) (int64, error) {
	query, args, err := lit.ParseNamedQuery(
		db.Driver,
		"UPDATE refresh_tokens SET used = :used, used_at = :used_at WHERE token_hash = :hash AND used = :active AND revoked = :active",
		lit.P{"used": true, "used_at": shared.FormatAuthTime(usedAt), "hash": shared.HashAuthToken(token), "active": false},
	)
	if err != nil {
		return 0, err
	}
	res, err := ex.Exec(query, args...)
	if err != nil {
		return 0, err
	}
	return res.RowsAffected()
}

func (r *refreshTokenRepository) RevokeFamily(tx *sql.Tx, familyId string) error {
	if err := db.LockRefreshTokenFamily(tx, familyId); err != nil {
		return err
	}
	query, args, err := lit.ParseNamedQuery(
		db.Driver,
		"UPDATE refresh_tokens SET revoked = :revoked WHERE family_id = :family",
		lit.P{"revoked": true, "family": familyId},
	)
	if err != nil {
		return err
	}
	_, err = tx.Exec(query, args...)
	return err
}

// RevokeFamilyOfUser signs one connection out and reports whether there was
// one: an id that is unknown, already revoked or another user's changes nothing.
func (r *refreshTokenRepository) RevokeFamilyOfUser(tx *sql.Tx, familyId string, userId int) (bool, error) {
	if err := db.LockRefreshTokenFamily(tx, familyId); err != nil {
		return false, err
	}
	query, args, err := lit.ParseNamedQuery(
		db.Driver,
		"UPDATE refresh_tokens SET revoked = :revoked WHERE family_id = :family AND user_id = :user_id AND revoked = :active",
		lit.P{"revoked": true, "family": familyId, "user_id": userId, "active": false},
	)
	if err != nil {
		return false, err
	}
	res, err := tx.Exec(query, args...)
	if err != nil {
		return false, err
	}
	affected, err := res.RowsAffected()
	return affected > 0, err
}

// IsFamilyLive reports whether a family still has a token that was not revoked.
// Revoked rows are pruned, so a family without rows counts as revoked.
func (r *refreshTokenRepository) IsFamilyLive(ex lit.Executor, familyId string) (bool, error) {
	query, args, err := lit.ParseNamedQuery(
		db.Driver,
		"SELECT 1 FROM refresh_tokens WHERE family_id = :family AND revoked = :active LIMIT 1",
		lit.P{"family": familyId, "active": false},
	)
	if err != nil {
		return false, err
	}
	var one int
	err = ex.QueryRow(query, args...).Scan(&one)
	if errors.Is(err, sql.ErrNoRows) {
		return false, nil
	}
	return err == nil, err
}

// ListActiveByUser returns one row per family whose current token can still be redeemed. A
// family's live row is its newest one, so created_at is when the client last refreshed.
func (r *refreshTokenRepository) ListActiveByUser(ex lit.Executor, userId int, now time.Time) ([]*models.AgentConnection, error) {
	query, args, err := lit.ParseNamedQuery(
		db.Driver,
		`SELECT rt.family_id, rt.client_id, COALESCE(oc.name, ''), rt.scope, rt.created_at
			FROM refresh_tokens rt
			LEFT JOIN oauth_clients oc ON oc.id = rt.client_id
			WHERE rt.user_id = :user_id AND rt.revoked = :inactive AND rt.used = :inactive AND rt.expires_at > :now
			ORDER BY rt.created_at DESC`,
		lit.P{"user_id": userId, "inactive": false, "now": shared.FormatAuthTime(now)},
	)
	if err != nil {
		return nil, err
	}
	rows, err := ex.Query(query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	connections := []*models.AgentConnection{}
	seen := map[string]bool{}
	for rows.Next() {
		var (
			c         models.AgentConnection
			createdAt string
		)
		if err := rows.Scan(&c.Id, &c.ClientId, &c.ClientName, &c.Scope, &createdAt); err != nil {
			return nil, err
		}
		if seen[c.Id] {
			continue
		}
		seen[c.Id] = true
		if c.LastActiveAt, err = shared.ParseAuthTime(createdAt); err != nil {
			return nil, err
		}
		connections = append(connections, &c)
	}
	return connections, rows.Err()
}

// usedRefreshTokenRetention is how long a consumed (rotated) token row is kept
// so a genuine replay can still be detected and revoke its family. Without a
// cap, every rotation would leave a row behind for the full 90-day expiry;
// after a month the row's only value is replay detection for a token an
// attacker can no longer redeem, so it is safe to drop. Revoked rows carry no
// signal at all (the family is already dead) and are dropped immediately,
// matching the PAT prune.
const usedRefreshTokenRetention = 30 * 24 * time.Hour

func (r *refreshTokenRepository) PruneExpired(ex lit.Executor, now time.Time) (int64, error) {
	query, args, err := lit.ParseNamedQuery(
		db.Driver,
		"DELETE FROM refresh_tokens WHERE expires_at < :cutoff OR revoked = :revoked OR (used = :used AND used_at < :used_cutoff)",
		lit.P{
			"cutoff":      shared.FormatAuthTime(now),
			"revoked":     true,
			"used":        true,
			"used_cutoff": shared.FormatAuthTime(now.Add(-usedRefreshTokenRetention)),
		},
	)
	if err != nil {
		return 0, err
	}
	res, err := ex.Exec(query, args...)
	if err != nil {
		return 0, err
	}
	return res.RowsAffected()
}

var RefreshTokenRepository = refreshTokenRepository{}
