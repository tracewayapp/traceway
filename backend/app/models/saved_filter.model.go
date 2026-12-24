package models

import (
	"time"

	"github.com/google/uuid"
)

// A nil OwnerId means project-wide. CreatedBy records authorship only: removing
// a user cascades their private filters and keeps the filters they shared.
type SavedFilter struct {
	Id        int       `json:"id" lit:"id"`
	ProjectId uuid.UUID `json:"projectId" lit:"project_id"`
	OwnerId   *int      `json:"ownerId" lit:"owner_id"`
	Page      string    `json:"page" lit:"page"`
	Name      string    `json:"name" lit:"name"`
	Query     string    `json:"query" lit:"query"`
	CreatedBy *int      `json:"createdBy" lit:"created_by"`
	CreatedAt time.Time `json:"createdAt" lit:"created_at"`
	UpdatedAt time.Time `json:"updatedAt" lit:"updated_at"`
}

type SavedFilterListItem struct {
	Id            int       `json:"id" lit:"id"`
	ProjectId     uuid.UUID `json:"projectId" lit:"project_id"`
	OwnerId       *int      `json:"ownerId" lit:"owner_id"`
	Page          string    `json:"page" lit:"page"`
	Name          string    `json:"name" lit:"name"`
	Query         string    `json:"query" lit:"query"`
	CreatedBy     *int      `json:"createdBy" lit:"created_by"`
	CreatedAt     time.Time `json:"createdAt" lit:"created_at"`
	UpdatedAt     time.Time `json:"updatedAt" lit:"updated_at"`
	CreatedByName *string   `json:"createdByName" lit:"created_by_name"`
}
