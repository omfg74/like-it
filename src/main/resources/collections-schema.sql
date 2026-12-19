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

CREATE TABLE IF NOT EXISTS card_collection_members (
  collection_id INTEGER NOT NULL REFERENCES card_collections(id) ON DELETE CASCADE,
  user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  PRIMARY KEY (collection_id, user_id)
);

CREATE INDEX IF NOT EXISTS idx_card_collection_members_user ON card_collection_members(user_id);

CREATE TABLE IF NOT EXISTS card_collection_contributions (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  collection_id INTEGER NOT NULL,
  member_id INTEGER NOT NULL,
  item_id INTEGER NOT NULL REFERENCES items(id) ON DELETE CASCADE,
  caption TEXT NOT NULL,
  UNIQUE (collection_id, member_id, item_id),
  FOREIGN KEY (collection_id, member_id) REFERENCES card_collection_members(collection_id, user_id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_card_collection_contributions_item ON card_collection_contributions(item_id);

CREATE TABLE IF NOT EXISTS card_collection_invites (
  collection_id INTEGER PRIMARY KEY REFERENCES card_collections(id) ON DELETE CASCADE,
  token_digest BLOB NOT NULL UNIQUE,
  expires_at INTEGER NOT NULL,
  accepted_by INTEGER REFERENCES users(id) ON DELETE CASCADE
);
