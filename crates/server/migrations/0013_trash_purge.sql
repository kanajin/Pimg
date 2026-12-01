CREATE TABLE purge_batches (
    id TEXT PRIMARY KEY,
    state TEXT NOT NULL CHECK(state IN ('preview','running','done','blocked')),
    created_at INTEGER NOT NULL DEFAULT (unixepoch()),
    error TEXT
);
CREATE TABLE purge_items (
    batch_id TEXT NOT NULL REFERENCES purge_batches(id) ON DELETE CASCADE,
    asset_id TEXT NOT NULL,
    version INTEGER NOT NULL,
    name TEXT NOT NULL,
    bytes INTEGER NOT NULL,
    status TEXT NOT NULL DEFAULT 'pending' CHECK(status IN ('pending','deleted','failed')),
    error TEXT,
    PRIMARY KEY(batch_id,asset_id)
);
CREATE TABLE purge_operations (
    asset_id TEXT PRIMARY KEY,
    batch_id TEXT NOT NULL REFERENCES purge_batches(id),
    plan TEXT NOT NULL CHECK(json_valid(plan))
);
