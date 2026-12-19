'use strict';
const fs = require('fs');
const crypto = require('crypto');
const path = require('path');
const { DatabaseSync } = require('node:sqlite');

let db = null;

const SCHEMA = `
CREATE TABLE IF NOT EXISTS settings (
  key TEXT PRIMARY KEY,
  value TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS clips (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  content TEXT NOT NULL,
  content_type TEXT NOT NULL DEFAULT 'text',
  lang TEXT,
  tags TEXT NOT NULL DEFAULT '[]',
  pinned INTEGER NOT NULL DEFAULT 0,
  favorite INTEGER NOT NULL DEFAULT 0,
  device TEXT,
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS files (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  name TEXT NOT NULL,
  mime TEXT NOT NULL DEFAULT 'application/octet-stream',
  size INTEGER NOT NULL DEFAULT 0,
  path TEXT NOT NULL,
  device TEXT,
  created_at INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS images (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  name TEXT NOT NULL,
  mime TEXT NOT NULL DEFAULT 'image/png',
  size INTEGER NOT NULL DEFAULT 0,
  width INTEGER,
  height INTEGER,
  path TEXT NOT NULL,
  thumb_path TEXT,
  public_token TEXT,
  device TEXT,
  created_at INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS shares (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  slug TEXT NOT NULL UNIQUE,
  target_type TEXT NOT NULL,
  target_id INTEGER NOT NULL,
  code TEXT,
  expires_at INTEGER,
  burn_after_read INTEGER NOT NULL DEFAULT 0,
  access_count INTEGER NOT NULL DEFAULT 0,
  created_at INTEGER NOT NULL
);
CREATE TABLE IF NOT EXISTS sessions (
  token TEXT PRIMARY KEY,
  created_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_clips_created ON clips(created_at DESC);
CREATE INDEX IF NOT EXISTS idx_files_created ON files(created_at DESC);
CREATE INDEX IF NOT EXISTS idx_images_created ON images(created_at DESC);
CREATE INDEX IF NOT EXISTS idx_shares_slug ON shares(slug);
`;

function openDB(dataDir) {
  fs.mkdirSync(dataDir, { recursive: true });
  db = new DatabaseSync(path.join(dataDir, 'localhub.db'));
  db.exec('PRAGMA journal_mode = WAL;');
  db.exec('PRAGMA busy_timeout = 5000;');
  db.exec(SCHEMA);
  migrate(db);
  return db;
}

function getDB() {
  if (!db) throw new Error('DB not opened');
  return db;
}

/** 轻量迁移:旧库补列并回填 */
function migrate(db) {
  const cols = db.prepare('PRAGMA table_info(images)').all().map(r => r.name);
  if (!cols.includes('public_token')) {
    db.exec('ALTER TABLE images ADD COLUMN public_token TEXT');
  }
  // 图片直链令牌:旧图片补随机令牌,直链不再能靠自增 id 枚举
  const missing = db.prepare('SELECT id FROM images WHERE public_token IS NULL OR public_token = \'\'').all();
  const upd = db.prepare('UPDATE images SET public_token = ? WHERE id = ?');
  for (const row of missing) upd.run(crypto.randomBytes(16).toString('hex'), row.id);
}

function closeDB() {
  if (db) { try { db.close(); } catch { /* ignore */ } db = null; }
}

module.exports = { openDB, getDB, closeDB };
