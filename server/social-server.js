// Seraphiym social server — v2
// Storage: Postgres when DATABASE_URL is set (see schema.sql), otherwise
// the original JSON-file storage (DATA_FILE, default ./social-data.json).
// If DATABASE_URL is set but the database cannot be reached, the server
// logs the error and falls back to JSON storage instead of crashing.
// Only dependency: pg (only loaded when DATABASE_URL is set).
// Endpoints: GET /health, POST /register, POST /login, GET /posts (cursor
// pagination), POST /posts, PATCH /posts/:id, DELETE /posts/:id (owner only),
// POST /like (toggle), POST /comment, POST /follow, POST /unfollow,
// POST /media (auth, raw body, 20 MB cap), GET /media/:id (range support).
const http = require('http'), fs = require('fs'), path = require('path'), crypto = require('crypto');
const PORT = process.env.PORT || 8090;
const FILE = process.env.DATA_FILE || './social-data.json';
const DATABASE_URL = process.env.DATABASE_URL || '';

let pool = null;          // pg Pool when Postgres is up
let storage = 'json';     // 'postgres' | 'json'

// ---------- JSON-file backend (original behaviour) ----------
let db = { users: [], posts: [], tokens: {}, likes: [], follows: [], media: [] };
try { const d = JSON.parse(fs.readFileSync(FILE, 'utf8')); db = Object.assign({ likes: [], follows: [], media: [] }, d); } catch (e) {}
if (!Array.isArray(db.likes)) db.likes = [];
if (!Array.isArray(db.follows)) db.follows = [];
if (!Array.isArray(db.media)) db.media = [];
function save() { try { fs.writeFileSync(FILE, JSON.stringify(db, null, 2)); } catch (e) { console.error('save failed:', e.message); } }

function hash(pw, salt) { return crypto.scryptSync(pw, salt, 32).toString('hex'); }
function send(res, code, obj) {
  res.writeHead(code, { 'Content-Type': 'application/json', 'Access-Control-Allow-Origin': '*', 'Access-Control-Allow-Headers': 'Content-Type,Authorization', 'Access-Control-Allow-Methods': 'GET,POST,PATCH,DELETE,OPTIONS' });
  res.end(JSON.stringify(obj));
}
function readBody(req) { return new Promise(r => { let d = ''; req.on('data', c => d += c); req.on('end', () => { try { r(JSON.parse(d || '{}')); } catch (e) { r({}); } }); }); }
function newPostId() { return 'p' + Date.now().toString(36) + crypto.randomBytes(3).toString('hex'); }
function trim(s, max) { s = (s == null ? '' : String(s)).trim(); return max && s.length > max ? s.slice(0, max) : s; }
function normHandle(h) { h = trim(h); if (h && !h.startsWith('@')) h = '@' + h; return h; }

// ---------- rate limiting (in-memory) ----------
const buckets = new Map();
function rateLimit(key, max, windowMs) {
  const now = Date.now();
  const arr = (buckets.get(key) || []).filter(t => now - t < windowMs);
  if (arr.length >= max) return false;
  arr.push(now); buckets.set(key, arr);
  return true;
}

// ---------- Postgres backend ----------
const DDL = `
CREATE TABLE IF NOT EXISTS users (
  id SERIAL PRIMARY KEY,
  name TEXT NOT NULL,
  handle TEXT NOT NULL UNIQUE,
  salt TEXT NOT NULL,
  password_hash TEXT NOT NULL,
  created TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TABLE IF NOT EXISTS tokens (
  token TEXT PRIMARY KEY,
  handle TEXT NOT NULL,
  created TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TABLE IF NOT EXISTS follows (
  follower_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  followed_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  created TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY (follower_id, followed_id)
);
CREATE TABLE IF NOT EXISTS posts (
  id TEXT PRIMARY KEY,
  author TEXT NOT NULL,
  title TEXT NOT NULL DEFAULT 'New post',
  text TEXT NOT NULL DEFAULT '',
  tags TEXT NOT NULL DEFAULT '#Seraphiym',
  media_url TEXT,
  views INTEGER NOT NULL DEFAULT 1,
  created TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TABLE IF NOT EXISTS likes (
  post_id TEXT NOT NULL REFERENCES posts(id) ON DELETE CASCADE,
  user_handle TEXT NOT NULL,
  created TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY (post_id, user_handle)
);
CREATE TABLE IF NOT EXISTS comments (
  id SERIAL PRIMARY KEY,
  post_id TEXT NOT NULL REFERENCES posts(id) ON DELETE CASCADE,
  author TEXT NOT NULL,
  text TEXT NOT NULL,
  parent_id INTEGER REFERENCES comments(id) ON DELETE SET NULL,
  created TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE TABLE IF NOT EXISTS media (
  id TEXT PRIMARY KEY,
  owner TEXT NOT NULL,
  name TEXT NOT NULL DEFAULT 'media',
  content_type TEXT NOT NULL,
  size INTEGER NOT NULL,
  data BYTEA NOT NULL,
  created TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS idx_posts_created ON posts (created DESC, id DESC);
CREATE INDEX IF NOT EXISTS idx_posts_author ON posts (author);
CREATE INDEX IF NOT EXISTS idx_likes_post ON likes (post_id);
CREATE INDEX IF NOT EXISTS idx_comments_post ON comments (post_id, created ASC);
CREATE INDEX IF NOT EXISTS idx_follows_follower ON follows (follower_id);
`;

async function initPostgres() {
  if (!DATABASE_URL) return false;
  let pg;
  try { pg = require('pg'); } catch (e) { console.error('DATABASE_URL is set but the pg package is not installed; using JSON storage.'); return false; }
  const p = new pg.Pool({ connectionString: DATABASE_URL, connectionTimeoutMillis: 5000 });
  try {
    await p.query('SELECT 1');
    let sql = DDL;
    try { sql = fs.readFileSync(path.join(__dirname, 'schema.sql'), 'utf8'); } catch (e) { /* fall back to inline DDL */ }
    await p.query(sql);
    pool = p; storage = 'postgres';
    console.log('Seraphiym social server: Postgres storage active');
    return true;
  } catch (e) {
    console.error('Postgres unreachable (' + e.message + '); falling back to JSON storage.');
    try { await p.end(); } catch (_) {}
    return false;
  }
}

// ---------- storage helpers (same shapes in both backends) ----------
async function findUser(handle) {
  if (storage === 'postgres') {
    const r = await pool.query('SELECT id, name, handle, salt, password_hash AS hash, created FROM users WHERE handle = $1', [handle]);
    return r.rows[0] || null;
  }
  return db.users.find(u => u.handle === handle) || null;
}
async function createUser(name, handle, salt, pwHash) {
  if (storage === 'postgres') {
    await pool.query('INSERT INTO users (name, handle, salt, password_hash) VALUES ($1,$2,$3,$4)', [name, handle, salt, pwHash]);
    return;
  }
  db.users.push({ name, handle, salt, hash: pwHash, created: new Date().toISOString() });
  save();
}
async function issueToken(handle) {
  const token = crypto.randomBytes(24).toString('hex');
  if (storage === 'postgres') {
    await pool.query('INSERT INTO tokens (token, handle) VALUES ($1,$2)', [token, handle]);
  } else {
    db.tokens[token] = handle; save();
  }
  return token;
}
async function authHandle(req) {
  const t = (req.headers.authorization || '').replace('Bearer ', '').trim();
  if (!t) return null;
  if (storage === 'postgres') {
    const r = await pool.query('SELECT handle FROM tokens WHERE token = $1', [t]);
    return r.rows[0] ? r.rows[0].handle : null;
  }
  return db.tokens[t] || null;
}
async function counts() {
  if (storage === 'postgres') {
    const r = await pool.query('SELECT (SELECT count(*) FROM users) AS users, (SELECT count(*) FROM posts) AS posts');
    return { users: Number(r.rows[0].users), posts: Number(r.rows[0].posts) };
  }
  return { users: db.users.length, posts: db.posts.length };
}

// Shape a post the way the app expects: {id, creator, title, text, tags,
// media_url, likes, views, comments:[{by, text, parent_id}], created}
async function shapePost(row) {
  let likes = 0, comments = [];
  if (storage === 'postgres') {
    const lr = await pool.query('SELECT count(*) AS c FROM likes WHERE post_id = $1', [row.id]);
    likes = Number(lr.rows[0].c);
    const cr = await pool.query('SELECT author AS by, text, parent_id FROM comments WHERE post_id = $1 ORDER BY created ASC, id ASC', [row.id]);
    comments = cr.rows.map(c => ({ by: c.by, text: c.text, parent_id: c.parent_id }));
  } else {
    likes = db.likes.filter(l => l.post === row.id).length;
    const src = db.posts.find(p => p.id === row.id);
    comments = (src && src.comments) ? src.comments : [];
  }
  return {
    id: row.id, creator: row.author || row.creator, title: row.title, text: row.text,
    tags: row.tags, media_url: row.media_url || null, likes, views: row.views || 1,
    comments, created: row.created instanceof Date ? row.created.toISOString() : row.created
  };
}


async function findPostById(id) {
  if (storage === 'postgres') {
    const r = await pool.query('SELECT id, author, title, text, tags, media_url, views, created FROM posts WHERE id = $1', [id]);
    const row = r.rows[0];
    return row ? { id: row.id, author: row.author, title: row.title, text: row.text, tags: row.tags, media_url: row.media_url, views: row.views, created: row.created } : null;
  }
  const p = db.posts.find(x => x.id === id);
  return p ? { id: p.id, author: p.creator, title: p.title, text: p.text, tags: p.tags, media_url: p.media_url, views: p.views, created: p.created } : null;
}
async function updatePost(id, fields) {
  if (storage === 'postgres') {
    const sets = [], params = [];
    let n = 1;
    for (const k of ['title', 'text', 'tags', 'media_url']) {
      if (fields[k] !== undefined) { sets.push(k + '=$' + n); params.push(fields[k]); n++; }
    }
    if (!sets.length) return false;
    params.push(id);
    await pool.query('UPDATE posts SET ' + sets.join(', ') + ' WHERE id = $' + n, params);
    return true;
  }
  const p = db.posts.find(x => x.id === id);
  if (!p) return false;
  Object.assign(p, fields);
  save();
  return true;
}
async function deletePost(id) {
  if (storage === 'postgres') {
    await pool.query('DELETE FROM posts WHERE id = $1', [id]);
    return true;
  }
  const i = db.posts.findIndex(x => x.id === id);
  if (i < 0) return false;
  db.posts.splice(i, 1);
  db.likes = db.likes.filter(l => l.post !== id);
  save();
  return true;
}
async function listPosts(cursor, limit) {
  if (storage === 'postgres') {
    let rows, params = [limit + 1];
    if (cursor) {
      const sep = cursor.indexOf('|');
      const cCreated = cursor.slice(0, sep), cId = cursor.slice(sep + 1);
      if (sep > 0 && cId && !isNaN(Date.parse(cCreated))) {
        rows = (await pool.query(
          'SELECT id, author, title, text, tags, media_url, views, created FROM posts ' +
          'WHERE (created, id) < ($2::timestamptz, $3) ORDER BY created DESC, id DESC LIMIT $1',
          [limit + 1, cCreated, cId])).rows;
      }
    }
    if (!rows) {
      rows = (await pool.query(
        'SELECT id, author, title, text, tags, media_url, views, created FROM posts ORDER BY created DESC, id DESC LIMIT $1',
        params)).rows;
    }
    const hasMore = rows.length > limit;
    const page = hasMore ? rows.slice(0, limit) : rows;
    const out = [];
    for (const r of page) out.push(await shapePost(r));
    let nextCursor = null;
    if (hasMore) {
      const last = page[page.length - 1];
      const c = last.created instanceof Date ? last.created.toISOString() : last.created;
      nextCursor = c + '|' + last.id;
    }
    return { posts: out, nextCursor };
  }
  // JSON backend: newest first, same cursor format (created|id)
  const all = db.posts.slice().sort((a, b) => (b.created + b.id).localeCompare(a.created + a.id));
  let start = 0;
  if (cursor) {
    const sep = cursor.indexOf('|');
    const cCreated = cursor.slice(0, sep), cId = cursor.slice(sep + 1);
    const idx = all.findIndex(p => p.created === cCreated && p.id === cId);
    if (idx >= 0) start = idx + 1;
  }
  const page = all.slice(start, start + limit);
  const hasMore = start + limit < all.length;
  const out = [];
  for (const p of page) out.push(await shapePost({ id: p.id, author: p.creator, title: p.title, text: p.text, tags: p.tags, media_url: p.media_url, views: p.views, created: p.created }));
  const nextCursor = hasMore && page.length ? page[page.length - 1].created + '|' + page[page.length - 1].id : null;
  return { posts: out, nextCursor };
}


// ---------- media uploads (post photo/video/audio) ----------
const MEDIA_MAX_BYTES = 20 * 1024 * 1024;
const MEDIA_TYPES = {
  'video/mp4': 'mp4', 'video/webm': 'webm',
  'audio/mpeg': 'mp3', 'audio/mp4': 'm4a', 'audio/x-m4a': 'm4a', 'audio/wav': 'wav',
  'audio/x-wav': 'wav', 'audio/ogg': 'ogg', 'audio/aac': 'aac', 'audio/flac': 'flac', 'audio/webm': 'webm',
  'image/jpeg': 'jpg', 'image/png': 'png', 'image/gif': 'gif', 'image/webp': 'webp'
};
function mediaExtForType(ct) { return MEDIA_TYPES[ct] || null; }
function readRawBody(req, maxBytes) {
  return new Promise((resolve, reject) => {
    const chunks = []; let total = 0; let over = false;
    req.on('data', c => { total += c.length; if (total > maxBytes) { over = true; return; } chunks.push(c); });
    req.on('end', () => over ? reject(Object.assign(new Error('too large'), { code: 'TOO_LARGE' })) : resolve(Buffer.concat(chunks)));
    req.on('error', reject);
  });
}
async function saveMedia(owner, name, contentType, buf) {
  const id = 'm' + Date.now().toString(36) + crypto.randomBytes(6).toString('hex');
  if (storage === 'postgres') {
    await pool.query('INSERT INTO media (id, owner, name, content_type, size, data) VALUES ($1,$2,$3,$4,$5,$6)',
      [id, owner, name, contentType, buf.length, buf]);
  } else {
    db.media.push({ id, owner, name, content_type: contentType, size: buf.length, data: buf.toString('base64'), created: new Date().toISOString() });
    save();
  }
  return id;
}
async function loadMedia(id) {
  if (storage === 'postgres') {
    const r = await pool.query('SELECT id, owner, name, content_type, size, data FROM media WHERE id = $1', [id]);
    if (!r.rows.length) return null;
    const row = r.rows[0];
    return { id: row.id, owner: row.owner, name: row.name, content_type: row.content_type, size: row.size, data: row.data };
  }
  const m = db.media.find(x => x.id === id);
  if (!m) return null;
  return { id: m.id, owner: m.owner, name: m.name, content_type: m.content_type, size: m.size, data: Buffer.from(m.data, 'base64') };
}

// ---------- OAuth sign-in (Google / Facebook / TikTok / GitHub) ----------
// Driven only by server environment variables. Until a provider's client
// id/secret are set on the server, its button reports "not set up yet".
const OAUTH_REDIRECT_BASE = (process.env.OAUTH_REDIRECT_BASE || 'https://seraphiym-social.onrender.com').replace(/\/$/, '');
const OAUTH_PROVIDERS = {
  google: {
    clientId: process.env.GOOGLE_CLIENT_ID || '', clientSecret: process.env.GOOGLE_CLIENT_SECRET || '',
    authUrl: 'https://accounts.google.com/o/oauth2/v2/auth', scope: 'openid email profile',
    tokenUrl: 'https://oauth2.googleapis.com/token', userUrl: 'https://openidconnect.googleapis.com/v1/userinfo'
  },
  facebook: {
    clientId: process.env.FACEBOOK_CLIENT_ID || '', clientSecret: process.env.FACEBOOK_CLIENT_SECRET || '',
    authUrl: 'https://www.facebook.com/v19.0/dialog/oauth', scope: 'public_profile,email',
    tokenUrl: 'https://graph.facebook.com/v19.0/oauth/access_token', userUrl: 'https://graph.facebook.com/me?fields=id,name,email'
  },
  tiktok: {
    clientId: process.env.TIKTOK_CLIENT_KEY || '', clientSecret: process.env.TIKTOK_CLIENT_SECRET || '',
    authUrl: 'https://www.tiktok.com/v2/auth/authorize/', scope: 'user.info.basic',
    tokenUrl: 'https://open.tiktokapis.com/v2/oauth/token/', userUrl: 'https://open.tiktokapis.com/v2/user/info/?fields=open_id,display_name'
  },
  github: {
    clientId: process.env.GITHUB_CLIENT_ID || '', clientSecret: process.env.GITHUB_CLIENT_SECRET || '',
    authUrl: 'https://github.com/login/oauth/authorize', scope: 'read:user user:email',
    tokenUrl: 'https://github.com/login/oauth/access_token', userUrl: 'https://api.github.com/user'
  }
};
const oauthStates = new Map();
function oauthConfigured(name) { const c = OAUTH_PROVIDERS[name]; return !!(c && c.clientId && c.clientSecret); }
function oauthRedirectUri(name) { return OAUTH_REDIRECT_BASE + '/auth/' + name + '/callback'; }
async function oauthUser(name, profile) {
  const rawId = String(profile.sub || profile.id || profile.open_id || '').replace(/[^A-Za-z0-9_-]/g, '').slice(0, 32);
  if (!rawId) return null;
  const handle = '@' + name + '_' + rawId;
  let user = await findUser(handle);
  if (!user) {
    const display = trim(profile.name || profile.display_name || profile.login || handle, 120) || handle;
    const salt = crypto.randomBytes(8).toString('hex');
    await createUser(display, handle, salt, hash(crypto.randomBytes(24).toString('hex'), salt));
    user = await findUser(handle);
  }
  const token = await issueToken(handle);
  return { token, handle, name: user ? user.name : handle };
}

const server = http.createServer(async (req, res) => {
  try {
    if (req.method === 'OPTIONS') return send(res, 200, { ok: true });
    const url = new URL(req.url, 'http://x');
    const ip = req.socket.remoteAddress || 'unknown';

    if (url.pathname === '/health') {
      const c = await counts();
      return send(res, 200, { ok: true, users: c.users, posts: c.posts, storage });
    }

    if (url.pathname === '/register' && req.method === 'POST') {
      if (!rateLimit('auth:' + ip, 10, 15 * 60 * 1000)) return send(res, 429, { error: 'too many requests' });
      const b = await readBody(req);
      const name = trim(b.name, 120), handle = normHandle(b.handle);
      if (!name || !handle || !b.password || String(b.password).length < 4)
        return send(res, 400, { error: 'name, handle, password required' });
      if (await findUser(handle)) return send(res, 409, { error: 'handle exists' });
      const salt = crypto.randomBytes(8).toString('hex');
      await createUser(name, handle, salt, hash(b.password, salt));
      return send(res, 200, { ok: true, handle });
    }

    if (url.pathname === '/login' && req.method === 'POST') {
      if (!rateLimit('auth:' + ip, 10, 15 * 60 * 1000)) return send(res, 429, { error: 'too many requests' });
      const b = await readBody(req);
      const handle = normHandle(b.handle);
      const u = await findUser(handle);
      if (!u || u.hash !== hash(b.password || '', u.salt)) return send(res, 401, { error: 'bad login' });
      const token = await issueToken(handle);
      return send(res, 200, { ok: true, token, name: u.name, handle });
    }


    if (url.pathname === '/auth/providers' && req.method === 'GET') {
      return send(res, 200, { ok: true, google: oauthConfigured('google'), facebook: oauthConfigured('facebook'), tiktok: oauthConfigured('tiktok'), github: oauthConfigured('github') });
    }
    const oauthStart = url.pathname.match(/^\/auth\/(google|facebook|tiktok|github)\/start$/);
    if (oauthStart && req.method === 'GET') {
      const name = oauthStart[1];
      if (!oauthConfigured(name)) return send(res, 501, { ok: false, error: name + ' sign-in is not set up yet' });
      const state = crypto.randomBytes(16).toString('hex');
      oauthStates.set(state, { provider: name, expires: Date.now() + 10 * 60 * 1000 });
      const c = OAUTH_PROVIDERS[name];
      const q = new URLSearchParams({ response_type: 'code', scope: c.scope, redirect_uri: oauthRedirectUri(name), state });
      q.set(name === 'tiktok' ? 'client_key' : 'client_id', c.clientId);
      res.writeHead(302, { Location: c.authUrl + '?' + q.toString() });
      return res.end();
    }
    const oauthCallback = url.pathname.match(/^\/auth\/(google|facebook|tiktok|github)\/callback$/);
    if (oauthCallback && req.method === 'GET') {
      const name = oauthCallback[1];
      if (!oauthConfigured(name)) return send(res, 501, { ok: false, error: name + ' sign-in is not set up yet' });
      const state = url.searchParams.get('state') || '';
      const saved = oauthStates.get(state);
      oauthStates.delete(state);
      if (!saved || saved.provider !== name || saved.expires < Date.now()) return send(res, 400, { ok: false, error: 'sign-in expired; try again' });
      const code = url.searchParams.get('code') || '';
      if (!code) return send(res, 400, { ok: false, error: 'sign-in was cancelled' });
      const c = OAUTH_PROVIDERS[name];
      const form = new URLSearchParams({ code, grant_type: 'authorization_code', redirect_uri: oauthRedirectUri(name) });
      if (name === 'tiktok') { form.set('client_key', c.clientId); form.set('client_secret', c.clientSecret); }
      else { form.set('client_id', c.clientId); form.set('client_secret', c.clientSecret); }
      const tr = await fetch(c.tokenUrl, { method: 'POST', headers: { 'Content-Type': 'application/x-www-form-urlencoded', Accept: 'application/json' }, body: form.toString() });
      const tj = await tr.json().catch(() => ({}));
      const access = tj.access_token || (tj.data && tj.data.access_token);
      if (!access) return send(res, 401, { ok: false, error: name + ' sign-in failed' });
      const ur = await fetch(c.userUrl, { headers: { Authorization: 'Bearer ' + access, Accept: 'application/vnd.github+json', 'User-Agent': 'Seraphiym-Social' } });
      const uj = await ur.json().catch(() => ({}));
      const profile = uj.data && uj.data.user ? uj.data.user : uj;
      const session = await oauthUser(name, profile);
      if (!session) return send(res, 401, { ok: false, error: name + ' sign-in failed' });
      const payload = encodeURIComponent(JSON.stringify(session));
      res.writeHead(302, { Location: 'seraphiym://auth?oauth=' + payload });
      return res.end();
    }

    if (url.pathname === '/media' && req.method === 'POST') {
      const h = await authHandle(req);
      if (!h) return send(res, 401, { error: 'login required' });
      if (!rateLimit('media:' + h, 20, 60 * 60 * 1000)) return send(res, 429, { error: 'too many uploads' });
      const ct = String(req.headers['content-type'] || '').split(';')[0].trim().toLowerCase();
      const ext = mediaExtForType(ct);
      if (!ext) return send(res, 415, { error: 'media type not allowed: ' + (ct || 'unknown') });
      let buf;
      try { buf = await readRawBody(req, MEDIA_MAX_BYTES); }
      catch (e) {
        if (e && e.code === 'TOO_LARGE') return send(res, 413, { error: 'media over the 20 MB upload limit' });
        return send(res, 400, { error: 'upload failed' });
      }
      if (!buf.length) return send(res, 400, { error: 'empty upload' });
      let name = 'media.' + ext;
      try { name = trim(decodeURIComponent(String(req.headers['x-media-name'] || '')), 160) || name; } catch (e) {}
      const id = await saveMedia(h, name, ct, buf);
      return send(res, 200, { ok: true, id, url: '/media/' + id + '.' + ext, size: buf.length, content_type: ct });
    }

    const mediaMatch = url.pathname.match(/^\/media\/([A-Za-z0-9_-]+)(?:\.[A-Za-z0-9]+)?$/);
    if (mediaMatch && (req.method === 'GET' || req.method === 'HEAD')) {
      const m = await loadMedia(mediaMatch[1]);
      if (!m) return send(res, 404, { error: 'media not found' });
      const data = m.data; const total = data.length;
      const headers = {
        'Content-Type': m.content_type,
        'Accept-Ranges': 'bytes',
        'Access-Control-Allow-Origin': '*',
        'Cache-Control': 'public, max-age=86400'
      };
      const range = String(req.headers.range || '').match(/^bytes=(\d*)-(\d*)$/);
      if (range && (range[1] !== '' || range[2] !== '')) {
        let start, end;
        if (range[1] === '') { const suffix = parseInt(range[2], 10); start = Math.max(0, total - suffix); end = total - 1; }
        else { start = parseInt(range[1], 10); end = range[2] === '' ? total - 1 : Math.min(parseInt(range[2], 10), total - 1); }
        if (isNaN(start) || isNaN(end) || start > end || start >= total) {
          res.writeHead(416, Object.assign({}, headers, { 'Content-Range': 'bytes */' + total }));
          return res.end();
        }
        res.writeHead(206, Object.assign({}, headers, {
          'Content-Range': 'bytes ' + start + '-' + end + '/' + total,
          'Content-Length': end - start + 1
        }));
        return res.end(req.method === 'HEAD' ? undefined : data.subarray(start, end + 1));
      }
      res.writeHead(200, Object.assign({}, headers, { 'Content-Length': total }));
      return res.end(req.method === 'HEAD' ? undefined : data);
    }

    if (url.pathname === '/posts' && req.method === 'GET') {
      let limit = parseInt(url.searchParams.get('limit') || '20', 10);
      if (isNaN(limit) || limit < 1) limit = 20;
      if (limit > 50) limit = 50;
      const cursor = url.searchParams.get('cursor') || null;
      return send(res, 200, await listPosts(cursor, limit));
    }

    if (url.pathname === '/posts' && req.method === 'POST') {
      const h = await authHandle(req);
      if (!h) return send(res, 401, { error: 'login required' });
      if (!rateLimit('act:' + h, 30, 60 * 1000)) return send(res, 429, { error: 'too many requests' });
      const b = await readBody(req);
      const title = trim(b.title, 120) || 'New post';
      const text = trim(b.text, 2000);
      if (!text) return send(res, 400, { error: 'post text required' });
      const tags = trim(b.tags, 200) || '#Seraphiym';
      const mediaUrl = trim(b.media_url, 500) || null;
      const p = { id: newPostId(), creator: h, title, text, tags, media_url: mediaUrl, likes: 0, views: 1, comments: [], created: new Date().toISOString() };
      if (storage === 'postgres') {
        await pool.query('INSERT INTO posts (id, author, title, text, tags, media_url, views, created) VALUES ($1,$2,$3,$4,$5,$6,1,$7)',
          [p.id, h, title, text, tags, mediaUrl, p.created]);
      } else {
        db.posts.push(p); save();
      }
      return send(res, 200, { ok: true, post: p });
    }

    if (url.pathname === '/like' && req.method === 'POST') {
      const h = await authHandle(req);
      if (!h) return send(res, 401, { error: 'login required' });
      if (!rateLimit('act:' + h, 30, 60 * 1000)) return send(res, 429, { error: 'too many requests' });
      const b = await readBody(req);
      const id = String(b.id || '');
      let liked = false, likes = 0;
      if (storage === 'postgres') {
        const exists = await pool.query('SELECT 1 FROM posts WHERE id = $1', [id]);
        if (!exists.rows.length) return send(res, 404, { error: 'post not found' });
        const had = await pool.query('SELECT 1 FROM likes WHERE post_id = $1 AND user_handle = $2', [id, h]);
        if (had.rows.length) {
          await pool.query('DELETE FROM likes WHERE post_id = $1 AND user_handle = $2', [id, h]);
          liked = false;
        } else {
          await pool.query('INSERT INTO likes (post_id, user_handle) VALUES ($1,$2)', [id, h]);
          liked = true;
        }
        likes = Number((await pool.query('SELECT count(*) AS c FROM likes WHERE post_id = $1', [id])).rows[0].c);
      } else {
        const p = db.posts.find(x => x.id === id);
        if (!p) return send(res, 404, { error: 'post not found' });
        const i = db.likes.findIndex(l => l.post === id && l.by === h);
        if (i >= 0) { db.likes.splice(i, 1); liked = false; }
        else { db.likes.push({ post: id, by: h, created: new Date().toISOString() }); liked = true; }
        likes = db.likes.filter(l => l.post === id).length;
        save();
      }
      return send(res, 200, { ok: true, liked, likes });
    }

    if (url.pathname === '/comment' && req.method === 'POST') {
      const h = await authHandle(req);
      if (!h) return send(res, 401, { error: 'login required' });
      if (!rateLimit('act:' + h, 30, 60 * 1000)) return send(res, 429, { error: 'too many requests' });
      const b = await readBody(req);
      const id = String(b.id || '');
      const text = trim(b.text, 2000);
      if (!text) return send(res, 400, { error: 'comment text required' });
      const parentId = b.parent_id ? parseInt(b.parent_id, 10) : null;
      if (storage === 'postgres') {
        const exists = await pool.query('SELECT 1 FROM posts WHERE id = $1', [id]);
        if (!exists.rows.length) return send(res, 404, { error: 'post not found' });
        if (parentId) {
          const pr = await pool.query('SELECT 1 FROM comments WHERE id = $1 AND post_id = $2', [parentId, id]);
          if (!pr.rows.length) return send(res, 400, { error: 'parent comment not found on this post' });
        }
        const r = await pool.query('INSERT INTO comments (post_id, author, text, parent_id) VALUES ($1,$2,$3,$4) RETURNING id',
          [id, h, text, parentId]);
        return send(res, 200, { ok: true, comment: { by: h, text, parent_id: parentId, id: r.rows[0].id } });
      }
      const p = db.posts.find(x => x.id === id);
      if (!p) return send(res, 404, { error: 'post not found' });
      const c = { by: h, text, parent_id: parentId };
      p.comments.push(c); save();
      return send(res, 200, { ok: true, comment: c });
    }

    if ((url.pathname === '/follow' || url.pathname === '/unfollow') && req.method === 'POST') {
      const h = await authHandle(req);
      if (!h) return send(res, 401, { error: 'login required' });
      if (!rateLimit('act:' + h, 30, 60 * 1000)) return send(res, 429, { error: 'too many requests' });
      const b = await readBody(req);
      const target = normHandle(b.handle);
      if (!target || target === h) return send(res, 400, { error: 'a valid handle to follow is required' });
      const follow = url.pathname === '/follow';
      if (storage === 'postgres') {
        const me = await pool.query('SELECT id FROM users WHERE handle = $1', [h]);
        const them = await pool.query('SELECT id FROM users WHERE handle = $1', [target]);
        if (!them.rows.length) return send(res, 404, { error: 'user not found' });
        if (follow) await pool.query('INSERT INTO follows (follower_id, followed_id) VALUES ($1,$2) ON CONFLICT DO NOTHING', [me.rows[0].id, them.rows[0].id]);
        else await pool.query('DELETE FROM follows WHERE follower_id = $1 AND followed_id = $2', [me.rows[0].id, them.rows[0].id]);
      } else {
        if (!db.users.some(u => u.handle === target)) return send(res, 404, { error: 'user not found' });
        const i = db.follows.findIndex(f => f.follower === h && f.followed === target);
        if (follow && i < 0) db.follows.push({ follower: h, followed: target, created: new Date().toISOString() });
        if (!follow && i >= 0) db.follows.splice(i, 1);
        save();
      }
      return send(res, 200, { ok: true, following: follow, handle: target });
    }


    const postIdMatch = url.pathname.match(/^\/posts\/([^\/]+)$/);
    if (postIdMatch && (req.method === 'PATCH' || req.method === 'DELETE')) {
      const h = await authHandle(req);
      if (!h) return send(res, 401, { error: 'login required' });
      if (!rateLimit('act:' + h, 30, 60 * 1000)) return send(res, 429, { error: 'too many requests' });
      const id = decodeURIComponent(postIdMatch[1]);
      const existing = await findPostById(id);
      // A delete that already landed is a success, not an error: the phone
      // writes deletes down and retries them until the server confirms, so
      // DELETE must be safe to repeat. PATCH still 404s. Login is still
      // required above, and an existing post is still owner-only below.
      if (!existing && req.method === 'DELETE') return send(res, 200, { ok: true, deleted: id, alreadyGone: true });
      if (!existing) return send(res, 404, { error: 'post not found' });
      if (existing.author !== h) return send(res, 403, { error: 'not your post' });
      if (req.method === 'DELETE') {
        await deletePost(id);
        return send(res, 200, { ok: true, deleted: id });
      }
      const b = await readBody(req);
      const fields = {};
      if (b.title !== undefined) fields.title = trim(b.title, 120) || 'New post';
      if (b.text !== undefined) {
        const t = trim(b.text, 2000);
        if (!t) return send(res, 400, { error: 'post text required' });
        fields.text = t;
      }
      if (b.tags !== undefined) fields.tags = trim(b.tags, 200) || '#Seraphiym';
      if (b.media_url !== undefined) fields.media_url = trim(b.media_url, 500) || null;
      if (!Object.keys(fields).length) return send(res, 400, { error: 'nothing to change' });
      await updatePost(id, fields);
      const updated = await findPostById(id);
      return send(res, 200, { ok: true, post: await shapePost(updated) });
    }

    return send(res, 404, { error: 'not found' });
  } catch (e) {
    console.error('request error:', e.message);
    return send(res, 500, { error: 'server error' });
  }
});

initPostgres().then(() => {
  server.listen(PORT, () => console.log('Seraphiym social server on ' + PORT + ' (storage: ' + storage + ')'));
});
