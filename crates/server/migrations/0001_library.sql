CREATE TABLE groups (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    name_key TEXT NOT NULL UNIQUE,
    directory TEXT NOT NULL UNIQUE
);

CREATE TABLE assets (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    path TEXT NOT NULL UNIQUE,
    group_id TEXT REFERENCES groups(id),
    sha256 TEXT NOT NULL,
    size INTEGER NOT NULL CHECK(size > 0),
    kind TEXT NOT NULL,
    mime TEXT NOT NULL,
    tags TEXT NOT NULL DEFAULT '[]' CHECK(json_valid(tags)),
    version INTEGER NOT NULL DEFAULT 0,
    ready INTEGER NOT NULL DEFAULT 0,
    thumbnail TEXT NOT NULL DEFAULT 'pending',
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now'))
);
CREATE INDEX assets_hash ON assets(sha256, size);
CREATE INDEX assets_group ON assets(group_id, ready);
CREATE INDEX assets_created ON assets(created_at DESC, id);

-- File changes and SQLite commits cannot be one atomic transaction.
-- Keep the operation until both the metadata commit and source cleanup finish.
CREATE TABLE file_operations (
    asset_id TEXT PRIMARY KEY REFERENCES assets(id),
    source TEXT NOT NULL,
    destination TEXT NOT NULL,
    group_id TEXT REFERENCES groups(id),
    tags TEXT NOT NULL,
    phase TEXT NOT NULL DEFAULT 'prepared'
);
