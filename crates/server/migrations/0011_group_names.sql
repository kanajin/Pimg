CREATE TABLE group_rename_operations (
    group_id TEXT PRIMARY KEY REFERENCES groups(id),
    plan TEXT NOT NULL
);
