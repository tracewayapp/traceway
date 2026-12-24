CREATE UNIQUE INDEX saved_filters_personal_name_idx ON saved_filters (project_id, page, owner_id, name) WHERE owner_id IS NOT NULL;
