CREATE TABLE access_sessions (
    token_hash TEXT PRIMARY KEY NOT NULL,
    credential_hash TEXT NOT NULL,
    created_at INTEGER NOT NULL,
    expires_at INTEGER NOT NULL
);
