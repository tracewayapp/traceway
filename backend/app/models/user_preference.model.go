package models

import "time"

// UserPreference is one setting a user keeps across browsers. Value is a JSON
// object whose shape belongs to the key, so a new preference needs no migration.
type UserPreference struct {
	Id        int       `json:"id" lit:"id"`
	UserId    int       `json:"userId" lit:"user_id"`
	PrefKey   string    `json:"prefKey" lit:"pref_key"`
	Value     string    `json:"value" lit:"value"`
	UpdatedAt time.Time `json:"updatedAt" lit:"updated_at"`
}
