//go:build transactional_pg

package controllers

import (
	"testing"
	"time"

	"github.com/tracewayapp/traceway/backend/v2/app/db"
	"github.com/tracewayapp/traceway/backend/v2/app/dbtest"
	"github.com/tracewayapp/traceway/backend/v2/app/models"
	"github.com/tracewayapp/traceway/backend/v2/app/repositories/transactional"
)

func TestSavedFiltersPostgres(t *testing.T) {
	dbtest.SetupPostgres(t, "../migrations/pg")
	tx, err := db.DB.Begin()
	if err != nil {
		t.Fatal(err)
	}
	defer tx.Rollback()
	project, err := transactional.ProjectRepository.Create(tx, "monitor", "opentelemetry")
	if err != nil {
		t.Fatal(err)
	}
	user, err := transactional.UserRepository.Create(tx, "user@example.test", "Test", "x")
	if err != nil {
		t.Fatal(err)
	}
	repo := transactional.SavedFilterRepository
	filter := &models.SavedFilter{ProjectId: project.Id, Page: "logs", Name: "Errors", Query: "minSeverity=17", CreatedBy: &user.Id, CreatedAt: time.Now(), UpdatedAt: time.Now()}
	if _, err = repo.Create(tx, filter); err != nil {
		t.Fatal(err)
	}
	filter.OwnerId = &user.Id
	filter.Query = "service=private"
	id, err := repo.Create(tx, filter)
	if err != nil {
		t.Fatal(err)
	}
	if got, err := repo.List(tx, project.Id, "logs", user.Id+1); err != nil || len(got) != 1 || got[0].OwnerId != nil {
		t.Fatalf("another user's list: %v %v", got, err)
	}
	if got, err := repo.Find(tx, project.Id, id, user.Id+1); err != nil || got != nil {
		t.Fatalf("private filter returned to another user: %v %v", got, err)
	}
	own, err := repo.Find(tx, project.Id, id, user.Id)
	if err != nil || own == nil || own.OwnerId == nil || *own.OwnerId != user.Id {
		t.Fatalf("load own filter: %v %v", own, err)
	}
	own.Name = "Renamed"
	if err := repo.Update(tx, own); err != nil {
		t.Fatal(err)
	}
	if got, err := repo.Find(tx, project.Id, id, user.Id); err != nil || got == nil || got.Name != "Renamed" {
		t.Fatalf("rename: %v %v", got, err)
	}
	if err := repo.Delete(tx, own); err != nil {
		t.Fatal(err)
	}
	if got, err := repo.List(tx, project.Id, "logs", user.Id); err != nil || len(got) != 1 || got[0].Query != "minSeverity=17" {
		t.Fatalf("after deleting personal copy: %v %v", got, err)
	}
}
