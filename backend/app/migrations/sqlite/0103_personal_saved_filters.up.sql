ALTER TABLE saved_filters ADD COLUMN owner_id INTEGER REFERENCES users(id) ON DELETE CASCADE;
CREATE UNIQUE INDEX saved_filters_shared_name_idx ON saved_filters (project_id, page, name) WHERE owner_id IS NULL;
CREATE UNIQUE INDEX saved_filters_personal_name_idx ON saved_filters (project_id, page, owner_id, name) WHERE owner_id IS NOT NULL;
DROP INDEX saved_filters_project_page_name_idx;
