CREATE TABLE asset_locations (
    asset_id TEXT NOT NULL REFERENCES assets(id) ON DELETE CASCADE,
    group_id TEXT REFERENCES groups(id),
    path TEXT NOT NULL UNIQUE,
    PRIMARY KEY(asset_id, path)
);
CREATE UNIQUE INDEX location_per_group ON asset_locations(asset_id, group_id) WHERE group_id IS NOT NULL;
CREATE UNIQUE INDEX location_ungrouped ON asset_locations(asset_id) WHERE group_id IS NULL;
CREATE INDEX locations_group ON asset_locations(group_id, asset_id);
INSERT INTO asset_locations(asset_id, group_id, path)
    SELECT id, group_id, path FROM assets WHERE ready=1;

CREATE TABLE membership_operations (
    asset_id TEXT PRIMARY KEY REFERENCES assets(id),
    plan TEXT NOT NULL CHECK(json_valid(plan)),
    phase TEXT NOT NULL DEFAULT 'prepared' CHECK(phase IN ('prepared','committed'))
);
