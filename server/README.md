# Seraphiym Social Server

Run: `node server/social-server.js`

Endpoints: `GET /health`, `POST /register`, `POST /login`, `GET /posts`, `POST /posts`, `POST /like`, `POST /comment`.

Deploy this on an HTTPS host, then put its address in the app Accounts tab. Passwords are hashed with scrypt on the server. For public launch, move data to a real database, add rate limits, moderation, backups, and abuse controls.
