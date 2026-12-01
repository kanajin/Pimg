CREATE TABLE edit_jobs (
    id TEXT PRIMARY KEY,
    client_key TEXT NOT NULL UNIQUE,
    asset_id TEXT NOT NULL REFERENCES assets(id),
    request TEXT NOT NULL CHECK(json_valid(request)),
    state TEXT NOT NULL DEFAULT 'queued' CHECK(state IN ('queued','running','publishing','complete','failed','canceled')),
    cancel_requested INTEGER NOT NULL DEFAULT 0,
    result TEXT CHECK(result IS NULL OR json_valid(result)),
    error TEXT,
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now'))
);
CREATE INDEX edit_jobs_state ON edit_jobs(state, created_at);
CREATE TABLE edit_operations (
    job_id TEXT PRIMARY KEY REFERENCES edit_jobs(id),
    plan TEXT NOT NULL CHECK(json_valid(plan)),
    phase TEXT NOT NULL DEFAULT 'prepared' CHECK(phase IN ('prepared','committed'))
);
CREATE TABLE asset_versions (
    id TEXT PRIMARY KEY,
    asset_id TEXT NOT NULL REFERENCES assets(id),
    content TEXT NOT NULL CHECK(json_valid(content)),
    locations TEXT NOT NULL CHECK(json_valid(locations)),
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ','now'))
);
CREATE INDEX asset_versions_asset ON asset_versions(asset_id, created_at);
