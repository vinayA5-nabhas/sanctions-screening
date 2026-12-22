-- Add Beider-Morse phonetic key column for cross-language transliteration candidate recall
ALTER TABLE sanctions_names
    ADD COLUMN beider_morse_key VARCHAR(64) NOT NULL DEFAULT '';

-- Index Beider-Morse keys per snapshot for fast phonetic candidate retrieval
CREATE INDEX idx_sanctions_names_snapshot_bm
    ON sanctions_names (snapshot_id, beider_morse_key);

-- Add GIN trigram index on sorted_tokens so reordered fuzzy queries stay index-accelerated
CREATE INDEX idx_sanctions_names_sorted_trgm
    ON sanctions_names USING GIN (sorted_tokens gin_trgm_ops);
