ALTER TABLE assets ADD COLUMN deleted_at TEXT;
CREATE INDEX assets_deleted ON assets(deleted_at, ready);
CREATE TABLE trash_entries (
    asset_id TEXT PRIMARY KEY REFERENCES assets(id) ON DELETE CASCADE,
    locations TEXT NOT NULL CHECK(json_valid(locations))
);
CREATE TABLE trash_operations (
    asset_id TEXT PRIMARY KEY REFERENCES assets(id),
    plan TEXT NOT NULL CHECK(json_valid(plan)),
    phase TEXT NOT NULL DEFAULT 'prepared' CHECK(phase IN ('prepared','committed'))
);
