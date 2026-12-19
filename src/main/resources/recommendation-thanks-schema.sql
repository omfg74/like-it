-- Одна благодарность за пару «оригинал + отправитель», с привязкой к подтвердившей её копии.
CREATE TABLE IF NOT EXISTS recommendation_thanks (
  source_item_id INTEGER NOT NULL REFERENCES items(id) ON DELETE CASCADE,
  sender_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  trial_item_id INTEGER NOT NULL UNIQUE REFERENCES want_trials(item_id) ON DELETE CASCADE,
  PRIMARY KEY (source_item_id, sender_id)
);

CREATE INDEX IF NOT EXISTS idx_recommendation_thanks_sender ON recommendation_thanks(sender_id);
