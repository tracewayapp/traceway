CREATE UNIQUE INDEX saved_filters_shared_name_idx ON saved_filters (project_id, page, name) WHERE owner_id IS NULL;
