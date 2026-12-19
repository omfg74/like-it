CREATE TABLE IF NOT EXISTS card_collections (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  owner_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  share_key TEXT NOT NULL UNIQUE,
  title TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_card_collections_owner ON card_collections(owner_id);

CREATE TABLE IF NOT EXISTS card_collection_entries (
  collection_id INTEGER NOT NULL REFERENCES card_collections(id) ON DELETE CASCADE,
  item_id INTEGER NOT NULL REFERENCES items(id) ON DELETE CASCADE,
  position INTEGER NOT NULL,
  caption TEXT NOT NULL,
  PRIMARY KEY (collection_id, item_id),
  UNIQUE (collection_id, position)
);

CREATE INDEX IF NOT EXISTS idx_card_collection_entries_item ON card_collection_entries(item_id);
