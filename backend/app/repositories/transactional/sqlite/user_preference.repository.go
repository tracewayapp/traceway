//go:build !transactional_pg

package sqlite

import (
	"database/sql"
	"time"

	"github.com/tracewayapp/lit/v2"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
)

type userPreferenceRepository struct{}

var UserPreferenceRepository = userPreferenceRepository{}

func (r *userPreferenceRepository) Find(tx *sql.Tx, userId int, key string) (*models.UserPreference, error) {
	return lit.SelectSingleNamed[models.UserPreference](
		tx,
		"SELECT id, user_id, pref_key, value, updated_at FROM user_preferences WHERE user_id = :user_id AND pref_key = :pref_key",
		lit.P{"user_id": userId, "pref_key": key},
	)
}

func (r *userPreferenceRepository) Upsert(tx *sql.Tx, userId int, key string, value string, now time.Time) error {
	query, args, err := lit.ParseNamedQuery(
		db.Driver,
		`INSERT INTO user_preferences (user_id, pref_key, value, updated_at)
		VALUES (:user_id, :pref_key, :value, :updated_at)
		ON CONFLICT (user_id, pref_key) DO UPDATE SET value = :value, updated_at = :updated_at`,
		lit.P{"user_id": userId, "pref_key": key, "value": value, "updated_at": now},
	)
	if err != nil {
		return err
	}
	return lit.UpdateNative(tx, query, args...)
}
