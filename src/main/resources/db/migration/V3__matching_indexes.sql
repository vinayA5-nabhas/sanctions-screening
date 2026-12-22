-- Index sorted_tokens per snapshot for fast order-independent normalized name lookups
CREATE INDEX idx_sanctions_names_snapshot_sorted
    ON sanctions_names (snapshot_id, sorted_tokens);
