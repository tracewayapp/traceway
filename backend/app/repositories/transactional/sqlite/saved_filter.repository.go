//go:build !transactional_pg

package sqlite

import (
	"database/sql"

	"github.com/google/uuid"
	"github.com/tracewayapp/lit/v2"
	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
)

type savedFilterRepository struct{}

var SavedFilterRepository = savedFilterRepository{}

const savedFilterColumns = "id, project_id, owner_id, page, name, query, created_by, created_at, updated_at"

func (r *savedFilterRepository) List(tx *sql.Tx, projectId uuid.UUID, page string, userId int) ([]*models.SavedFilterListItem, error) {
	return lit.SelectNamed[models.SavedFilterListItem](
		tx,
		"SELECT sf.id, sf.project_id, sf.owner_id, sf.page, sf.name, sf.query, sf.created_by, sf.created_at, sf.updated_at, u.name AS created_by_name"+
			" FROM saved_filters sf LEFT JOIN users u ON u.id = sf.created_by"+
			" WHERE sf.project_id = :project_id AND sf.page = :page"+
			" AND (sf.owner_id IS NULL OR sf.owner_id = :user_id) ORDER BY sf.name ASC, sf.id ASC",
		lit.P{"project_id": projectId, "page": page, "user_id": userId},
	)
}

func (r *savedFilterRepository) Find(tx *sql.Tx, projectId uuid.UUID, id, userId int) (*models.SavedFilter, error) {
	return lit.SelectSingleNamed[models.SavedFilter](
		tx,
		"SELECT "+savedFilterColumns+" FROM saved_filters WHERE id = :id AND project_id = :project_id AND (owner_id IS NULL OR owner_id = :user_id)",
		lit.P{"id": id, "project_id": projectId, "user_id": userId},
	)
}

func (r *savedFilterRepository) Create(tx *sql.Tx, filter *models.SavedFilter) (int, error) {
	return lit.Insert[models.SavedFilter](tx, filter)
}

// Include the original ownership in writes. A rename cannot change the author,
// publish a private query, or make a shared filter private.
func savedFilterScope(filter *models.SavedFilter) (string, lit.P) {
	args := lit.P{"id": filter.Id, "project_id": filter.ProjectId}
	const where = " WHERE id = :id AND project_id = :project_id"
	if filter.OwnerId == nil {
		return where + " AND owner_id IS NULL", args
	}
	args["owner_id"] = *filter.OwnerId
	return where + " AND owner_id = :owner_id", args
}

func (r *savedFilterRepository) Update(tx *sql.Tx, filter *models.SavedFilter) error {
	where, args := savedFilterScope(filter)
	args["name"], args["query"], args["updated_at"] = filter.Name, filter.Query, filter.UpdatedAt
	return lit.DeleteNamed(db.Driver, tx, "UPDATE saved_filters SET name = :name, query = :query, updated_at = :updated_at"+where, args)
}

func (r *savedFilterRepository) Delete(tx *sql.Tx, filter *models.SavedFilter) error {
	where, args := savedFilterScope(filter)
	return lit.DeleteNamed(db.Driver, tx, "DELETE FROM saved_filters"+where, args)
}
