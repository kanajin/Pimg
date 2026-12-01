CREATE TABLE group_deletion_operations (
    group_id TEXT PRIMARY KEY REFERENCES groups(id),
    plan TEXT NOT NULL CHECK(json_valid(plan))
);
