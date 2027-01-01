# Lantern API

Base URL: your server, for example `http://your-server:8329`. Bodies are JSON unless noted. This API has no version number and may change between releases.

## Authentication

Send `Authorization: Bearer <token>`. The web app uses the `lantern_session` cookie instead.

| Token | How to get it | Lifetime |
| --- | --- | --- |
| Session | `POST /api/auth/login` | 30 days by default (`JWT_EXPIRE_HOURS`) |
| Refresh | `POST /login` (`user.refreshToken`) | 90 days |
| API token (`yt_...`) | `POST /api/auth/tokens` | 1 to 3650 days, or no expiry |

API tokens have a scope: `full` works across the API, `mcp` only on `/mcp`. Routes marked **session** refuse API tokens.

Media requests (`GET`/`HEAD` under `/api/audio/`, `/api/abs/stream/`, `/api/items/` and `/archives/`) also accept `?token=`. Prefer the header, because URLs end up in logs.

**Access levels:** *public*, *user* (anyone signed in), *member* (in a family, children included), *adult* (family owner or parent), *owner*, *admin* (server admin), *card adder* (admin, or an adult whose family may add cards).

## Errors

Errors look like `{"detail": "message"}`. Validation errors (422) may return a list in `detail`.

| Status | Meaning |
| --- | --- |
| 400 / 422 | Invalid request |
| 401 | Not signed in, or the token expired |
| 403 | Not allowed |
| 404 | Not found, or not visible to this user |
| 409 | Conflict, such as a job already running |
| 429 | Too many attempts; see `Retry-After` |

When quiet hours or the daily limit stop a child from listening:

```json
{"detail": "rest", "reason": "quiet_hours", "until": "2027-01-02T07:00:00-08:00"}
```

`reason` is `quiet_hours` or `daily_limit`, with status 403.

## Quick start

```sh
curl -X POST http://your-server:8329/api/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"username": "parent", "password": "your-password"}'

curl http://your-server:8329/api/library -H 'Authorization: Bearer TOKEN'

curl http://your-server:8329/api/audio/SLUG/1 \
  -H 'Authorization: Bearer TOKEN' -H 'Range: bytes=0-' -o track
```

## Sign-in and tokens

| Request | Access | Notes |
| --- | --- | --- |
| `POST /api/auth/login` | public | `username`, `password`, optional `family`. Returns `token`, `user`, `households`, `needsHousehold`. 409 if the family name is needed |
| `POST /api/auth/household` | session | `{"id"}`: switch to another of your families |
| `GET /api/auth/me` | user | Current user, family and child rules |
| `PATCH /api/auth/me` | session | Change `username`, or the PIN with `current_pin` and `new_pin` |
| `POST /api/auth/password` | session | `current_password`, `new_password`. Ends other sign-ins |
| `POST /api/auth/logout` | public | Ends the sent session |
| `GET /api/auth/tokens` | session | List API tokens |
| `POST /api/auth/tokens` | session | `name`, `expires_days`, `scope`. The token is shown once |
| `DELETE /api/auth/tokens/{id}` | session | Revoke a token |
| `POST /api/auth/lock` | user | Turn on the parent lock |
| `POST /api/auth/verify-pin` | user | `{"pin"}`: lift the parent lock |

Children do not use `/api/auth/login`. They pick a profile on a home device: `GET /api/auth/profiles`, then `POST /api/auth/switch` with `user_id` and, if set, `pin`. Apps identify the device with the `X-Lantern-Family` header, using the `deviceToken` returned by a login with `"client": "app"`.

## Library and playback

| Request | Access | Notes |
| --- | --- | --- |
| `GET /api/library` | user | Query: `q`, `category`, `language`, `sort` (`title`, `recent`, `most_played`, `duration`) |
| `GET /api/library/has/{cardId}` | user | Whether a card ID exists |
| `GET /api/cards/{slug}` | user | One card |
| `GET /api/cards/{slug}/files` | user | Manifest and raw files |
| `GET /api/thumbnails/cards/{slug}` | user | WebP cover |
| `GET /api/audio/{slug}/{track}` | user | Audio; supports `Range` |
| `POST /api/library/{slug}/mark-finished` | user | |
| `POST /api/library/{slug}/clear-progress` | user | |
| `POST`, `DELETE /api/library/{slug}/up-next` | user | Add to or remove from Up Next |
| `POST /api/streams/heartbeat` | user | Report playback |
| `POST /api/streams/stop` | user | `{"session_id"}` |
| `GET /api/stats` | user | Own listening totals |

Results contain only what the signed-in user may see. Use each track's `audioUrl` as given: it can include a version that changes when the card's tracks change.

A card, shortened:

```json
{
  "slug": "example-book",
  "coverUrl": "/cache/example-book/cover.png",
  "card": {"Title": "Example Book", "Author": "A. Writer", "CardID": "abc12"},
  "tracks": [{"num": 1, "title": "Chapter 1", "duration": 312.5, "audioUrl": "/api/audio/example-book/1"}],
  "progress": null,
  "gainDb": null
}
```

Heartbeat body (`session_id` is any unique ID you choose for the playback):

```json
{"session_id": "my-player-123", "card_slug": "example-book", "track_num": 1,
 "position_sec": 42.0, "duration_sec": 312.5, "state": "playing"}
```

Send it at least every 20 seconds. A longer gap counts as only 20 seconds of listening.

To receive single-file books as chapters, send `X-Lantern-Features: chapters` or `?chapters=1`. Use it on heartbeats too, so track numbers match.

## Offline

| Request | Access | Notes |
| --- | --- | --- |
| `GET /api/offline/manifest` | user | Books, files and rules the device may keep |
| `GET /api/offline/cards/{slug}` | user | Manifest entry for one book |
| `PUT /api/offline/saved` | user | `deviceId`, `slugs`: every book saved on the device |
| `POST /api/offline/sync` | user | `deviceId`, `events`, optional `includeManifest`. At most 500 events |

An event has `id`, `slug`, `track`, `position`, `seconds`, `startedAt` and `endedAt` (Unix seconds). Resending the same `id` is safe.

## Downloads

Downloads must be turned on by the server admin, and do not work while the parent lock is on.

| Request | Access | Notes |
| --- | --- | --- |
| `GET /archives/{filename}` | user | The stored card file |
| `POST /api/cards/{slug}/edited-archive` | user | Make a copy with edits; returns `jobId` |
| `GET /api/edited-archives/{jobId}` | user | Status |
| `POST /api/edited-archives/{jobId}/cancel` | user | Cancel or delete |
| `GET /api/edited-archives/{jobId}/download` | user | 409 until ready |

## NFC links

| Request | Access | Notes |
| --- | --- | --- |
| `GET /api/nfc/links` | member | At most 200 links per family |
| `PUT /api/nfc/links/{cardId}` | adult, session | `slug`, `start` (`resume` or `beginning`), `loop` |
| `DELETE /api/nfc/links/{cardId}` | adult, session | |
| `PUT /api/nfc/relink` | adult, session | `{"allow"}`: allow replacing a card's own book |

## Family and children

| Request | Access | Notes |
| --- | --- | --- |
| `GET /api/household` | adult | Family and its people |
| `PATCH /api/household` | owner | `{"name"}` |
| `GET`, `POST /api/household/invites` | owner | Parent invites; `POST` needs a session |
| `GET`, `PUT /api/household/children/{id}/rules` | adult | Quiet hours, daily limit, approval, story lock, age filter |
| `GET`, `PUT`, `POST /api/household/children/{id}/shelf` | adult | `PUT` takes `slugs`, `POST` takes one `slug` |
| `DELETE /api/household/children/{id}/shelf/{slug}` | adult | |
| `GET`, `PUT /api/household/children/{id}/player-layout` | adult | |
| `PUT`, `DELETE /api/household/children/{id}/app-password` | adult, session | Password for Audiobookshelf apps |
| `GET /api/recap` | user | Lantern Recap |
| `GET`, `PUT /api/me/prefs` | user | |

## Audiobookshelf-compatible API

Enter the Lantern server address in an Audiobookshelf app. Lantern reports server version `2.26.0` and one library, `lantern-main`. Children sign in with the app password a parent sets.

| Area | Requests |
| --- | --- |
| Session | `GET /status`, `POST /login`, `POST /auth/refresh` (`X-Refresh-Token` header), `POST /logout`, `POST /api/authorize` |
| Libraries | `GET /api/libraries`, `GET /api/libraries/{id}`, plus `/items`, `/personalized`, `/search`, `/authors`, `/series`, `/narrators`, `/collections`, `/playlists` |
| Items | `GET /api/items/{id}`, `GET /api/items/{id}/cover`, `GET /api/items/{id}/file/{ino}`, `POST /api/items/{id}/play` |
| Playback | `POST /api/session/{id}/sync`, `POST /api/session/{id}/close`, `POST /api/session/local`, `POST /api/session/local-all` |
| Progress | `GET`, `POST`, `PATCH /api/me/progress/{id}`, `PATCH /api/me/progress/batch/update` |
| Bookmarks | `POST`, `PATCH /api/me/item/{id}/bookmark`, `DELETE /api/me/item/{id}/bookmark/{time}` |
| Authors, series | `GET /api/authors/{id}`, `GET /api/series/{id}` |
| Collections | `GET /api/collections`, `GET /api/collections/{id}`; changes need admin |
| Playlists | `GET`, `POST /api/playlists`, `GET`, `PATCH`, `DELETE /api/playlists/{id}` |
| Listening | `GET /api/me`, `GET /api/me/listening-sessions`, `GET /api/me/listening-stats` |

Only these parts of the Audiobookshelf API are covered.

## Administration

These routes serve the web app's admin pages and are the most likely to change. Access is admin unless noted.

| Area | Path |
| --- | --- |
| Accounts | `/api/admin/users` (adults: own family only) |
| Approvals | `/api/admin/approvals` (admin or adult) |
| Families, invites | `/api/admin/households`, `/api/admin/household-invites` |
| Sharing | `/api/admin/sharing`, `/api/admin/households/{id}/sharing` |
| Statistics | `/api/admin/analytics`, `/history`, `/digest` (admin or adult); `/streams`, `/logs`, `/library/stats` |
| Upload | `POST /api/admin/archives/upload`, `POST /api/admin/archives/upload-chunk` (`.7z`) |
| Card details, art | `/api/admin/cards/{slug}` |
| Create cards | `/api/admin/cards/drafts` (card adder) |
| Submitted cards | `/api/admin/card-submissions`; own family: `/api/family/card-submissions` (adult) |
| Collections, icons | `/api/admin/collections`, `/api/admin/icons` |
| Public-domain import | `/api/admin/sources` |
| Podcasts | `/api/admin/podcasts` |
| YouTube | `/api/admin/youtube` |
| Audiobookshelf servers | `/api/admin/abs-sources`, `/abs-cards`, `/abs-import`, `/abs-export` |
| AI | `/api/admin/ai` |
| Settings | `/api/admin/settings` |

## MCP

`/mcp` serves AI assistants over streamable HTTP. It needs a bearer token from an adult or the server admin; an `mcp`-scoped API token is recommended. Library and editing tools need the server admin. There are no delete tools.

## Health check

`GET /healthz` returns `{"ok": true}` without signing in.
