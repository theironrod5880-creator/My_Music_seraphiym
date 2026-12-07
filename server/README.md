# Seraphiym Social Server

Run: `node server/social-server.js`

## Endpoints

- `GET /health` — `{ok, users, posts, storage}` (`storage` is `postgres` or `json`)
- `POST /register` — `{name, handle, password}` → `{ok, handle}`
- `POST /login` — `{handle, password}` → `{ok, token, name, handle}`
- `GET /posts?cursor=<created>|<id>&limit=20` — `{posts, nextCursor}` (newest first; limit default 20, max 50)
- `POST /posts` (auth) — `{title, text, tags, media_url?}` → `{ok, post}` (text required, max 2000 chars; title max 120)
- `POST /like` (auth) — `{id}` → `{ok, liked, likes}` (toggles: liking twice removes the like)
- `POST /comment` (auth) — `{id, text, parent_id?}` → `{ok, comment}` (parent_id makes a reply)
- `POST /follow` / `POST /unfollow` (auth) — `{handle}` → `{ok, following, handle}`

Auth: `Authorization: Bearer <token>`. Passwords are hashed with scrypt + salt.
Rate limits: login/signup 10 attempts per 15 min per IP; post/like/comment/follow
30 per min per account. Over the limit returns 429 `{error: 'too many requests'}`.

## Storage

Postgres when `DATABASE_URL` is set (schema in `server/schema.sql`, applied
automatically at start). Without it, the server uses the original JSON-file
storage (`DATA_FILE`, default `./social-data.json`). If `DATABASE_URL` is set
but the database cannot be reached, the server logs the error and falls back
to JSON storage instead of crashing — check `/health` to see which storage
is active.

**No auto-migration:** accounts and posts in an old JSON data file do NOT move
into Postgres by themselves. After switching to Postgres, everyone
re-registers and re-posts. Keep a copy of the old JSON file if the posts in
it matter.

## Deploy on Render (free tier) — Earl's taps

1. On render.com, sign in with GitHub.
2. New → Blueprint, choose the `My_Music_seraphiym` repo, Apply.
3. The blueprint creates two things: the free web service `seraphiym-social`
   and the free Postgres database `seraphiym-db`, with `DATABASE_URL` wired
   between them. Wait for the deploy to finish.
4. Open the service address with `/health` added — it should answer
   `{"ok":true,"storage":"postgres",...}`.
5. Paste that service address into the app Accounts tab.

Costs after the free trial: the free Postgres is a trial (Render's free
database expires — check render.com/pricing for the current length, about
$6/month after that) and the free web service sleeps after 15 minutes idle
(about $7/month for always-on). Media storage is not included here.

## Media (R2) — Earl's step, not built yet

The server accepts an optional `media_url` on post creation and returns it
on posts, but there is no upload endpoint. To add photo/video uploads:

1. Create a Cloudflare R2 bucket (free tier: 10 GB storage a month).
2. Make the bucket public (or put it behind a public R2.dev / custom domain).
3. Set the bucket's public URL as `R2_PUBLIC_URL` on the Render service.
4. Upload photos to R2 and pass their public URLs as `media_url` when posting.

For public launch, still add: moderation, backups, and abuse controls.

## Local test (JSON fallback, no database needed)

```
DATA_FILE=/tmp/test-social.json PORT=18099 node server/social-server.js
curl localhost:18099/health
```
