CREATE TABLE IF NOT EXISTS users (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  username TEXT NOT NULL UNIQUE,
  display_name TEXT NOT NULL DEFAULT '',
  password_hash TEXT NOT NULL,
  role TEXT NOT NULL DEFAULT 'user' CHECK (role IN ('admin', 'user')),
  is_active INTEGER NOT NULL DEFAULT 1,
  telegram_id INTEGER,
  telegram_username TEXT NOT NULL DEFAULT '',
  confirm_code TEXT,
  confirm_code_expires TEXT,
  token_version INTEGER NOT NULL DEFAULT 0,
  created_at TEXT NOT NULL DEFAULT (datetime('now'))
);

-- Код подтверждения регистрации хранится в users.confirm_code / users.confirm_code_expires

CREATE TABLE IF NOT EXISTS items (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  title TEXT NOT NULL,
  category TEXT NOT NULL DEFAULT 'другое',
  comment TEXT NOT NULL DEFAULT '',
  link TEXT NOT NULL DEFAULT '',
  place TEXT NOT NULL DEFAULT '',
  lat REAL,
  lng REAL,
  is_public INTEGER NOT NULL DEFAULT 0,
  created_at TEXT NOT NULL DEFAULT (datetime('now')),
  updated_at TEXT NOT NULL DEFAULT (datetime('now'))
);

CREATE TABLE IF NOT EXISTS photos (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  item_id INTEGER NOT NULL REFERENCES items(id) ON DELETE CASCADE,
  filename TEXT NOT NULL,
  created_at TEXT NOT NULL DEFAULT (datetime('now'))
);

CREATE TABLE IF NOT EXISTS follows (
  follower_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  followee_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  created_at TEXT NOT NULL DEFAULT (datetime('now')),
  PRIMARY KEY (follower_id, followee_id)
);

CREATE INDEX IF NOT EXISTS idx_items_user ON items(user_id, is_public);
CREATE INDEX IF NOT EXISTS idx_photos_item ON photos(item_id);
CREATE INDEX IF NOT EXISTS idx_photos_filename ON photos(filename);
CREATE INDEX IF NOT EXISTS idx_follows_followee ON follows(followee_id);

CREATE TABLE IF NOT EXISTS tags (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  name TEXT NOT NULL UNIQUE
);

CREATE TABLE IF NOT EXISTS item_tags (
  item_id INTEGER NOT NULL REFERENCES items(id) ON DELETE CASCADE,
  tag_id INTEGER NOT NULL REFERENCES tags(id) ON DELETE CASCADE,
  PRIMARY KEY (item_id, tag_id)
);

CREATE INDEX IF NOT EXISTS idx_item_tags_tag ON item_tags(tag_id);

CREATE TABLE IF NOT EXISTS wants (
  user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  item_id INTEGER NOT NULL REFERENCES items(id) ON DELETE CASCADE,
  created_at TEXT NOT NULL DEFAULT (datetime('now')),
  PRIMARY KEY (user_id, item_id)
);

CREATE INDEX IF NOT EXISTS idx_wants_item ON wants(item_id);

-- Результат перехода «Попробовал»: ключ попытки для повторной отправки формы.
-- Оригинал может быть удалён; личная карточка при этом сохраняется.
CREATE TABLE IF NOT EXISTS want_trials (
  item_id INTEGER PRIMARY KEY REFERENCES items(id) ON DELETE CASCADE,
  user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  source_item_id INTEGER NOT NULL,
  attempt TEXT NOT NULL,
  UNIQUE (user_id, attempt)
);

-- Черновик импорта ссылки из Telegram. Карточки ещё нет, пока пользователь не нажмёт «Сохранить».
CREATE TABLE IF NOT EXISTS link_drafts (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  telegram_id INTEGER NOT NULL,
  user_id INTEGER NOT NULL,
  source_url TEXT NOT NULL,
  title TEXT NOT NULL,
  comment TEXT NOT NULL DEFAULT '',
  image BLOB,
  image_ext TEXT,
  created_at INTEGER NOT NULL,
  expires_at INTEGER NOT NULL,
  status TEXT NOT NULL DEFAULT 'open',
  item_id INTEGER
);

CREATE INDEX IF NOT EXISTS idx_link_drafts_telegram ON link_drafts(telegram_id, status);

-- Одноразовая ссылка /start для привязки уже существующего аккаунта.
CREATE TABLE IF NOT EXISTS telegram_link_tokens (
  token TEXT PRIMARY KEY,
  user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  expires_at INTEGER NOT NULL,
  used_at INTEGER
);

CREATE INDEX IF NOT EXISTS idx_telegram_link_user ON telegram_link_tokens(user_id);

-- Фото из личного чата. В книжку и ленту не попадает, пока нет карточки.
CREATE TABLE IF NOT EXISTS photo_drafts (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  chat_id INTEGER NOT NULL,
  telegram_id INTEGER NOT NULL,
  update_id INTEGER NOT NULL UNIQUE,
  message_id INTEGER NOT NULL CHECK (message_id > 0),
  filename TEXT NOT NULL,
  title TEXT NOT NULL DEFAULT '',
  comment TEXT NOT NULL DEFAULT '',
  awaiting_title INTEGER NOT NULL DEFAULT 0,
  title_update_id INTEGER,
  status TEXT NOT NULL DEFAULT 'open',
  item_id INTEGER,
  created_at INTEGER NOT NULL,
  expires_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_photo_drafts_chat ON photo_drafts(chat_id, telegram_id, status);
CREATE UNIQUE INDEX IF NOT EXISTS idx_photo_drafts_chat_message ON photo_drafts(chat_id, message_id);

-- Настройки распознавания этикеток. Ключ API здесь не хранится — только в окружении.
CREATE TABLE IF NOT EXISTS vision_settings (
  id INTEGER PRIMARY KEY CHECK (id = 1),
  enabled INTEGER NOT NULL DEFAULT 0,
  base_url TEXT NOT NULL DEFAULT '',
  model TEXT NOT NULL DEFAULT ''
);
