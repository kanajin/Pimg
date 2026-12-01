CREATE TABLE playback_cache (
    asset_id TEXT PRIMARY KEY REFERENCES assets(id) ON DELETE CASCADE,
    path TEXT NOT NULL UNIQUE,
    bytes INTEGER NOT NULL CHECK(bytes >= 0),
    accessed_at INTEGER NOT NULL DEFAULT (unixepoch())
);
CREATE INDEX playback_cache_lru ON playback_cache(accessed_at, asset_id);
CREATE TABLE playback_jobs (
    asset_id TEXT PRIMARY KEY REFERENCES assets(id) ON DELETE CASCADE,
    id TEXT NOT NULL UNIQUE,
    content TEXT NOT NULL,
    state TEXT NOT NULL CHECK(state IN ('running','ready','failed','canceled')),
    error TEXT
);
