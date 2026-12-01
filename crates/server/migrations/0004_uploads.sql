CREATE TABLE uploads (
    id TEXT PRIMARY KEY,
    client_key TEXT NOT NULL UNIQUE,
    name TEXT NOT NULL,
    size INTEGER NOT NULL CHECK(size > 0 AND size <= 2147483648),
    group_id TEXT REFERENCES groups(id),
    hashes TEXT NOT NULL CHECK(json_valid(hashes)),
    offset INTEGER NOT NULL DEFAULT 0 CHECK(offset >= 0 AND offset <= size),
    state TEXT NOT NULL DEFAULT 'uploading' CHECK(state IN ('uploading','committing','complete')),
    asset_id TEXT REFERENCES assets(id),
    duplicate INTEGER NOT NULL DEFAULT 0,
    group_added INTEGER NOT NULL DEFAULT 0,
    result TEXT CHECK(result IS NULL OR json_valid(result)),
    expires_at INTEGER NOT NULL
);
CREATE INDEX uploads_expiry ON uploads(state, expires_at);
