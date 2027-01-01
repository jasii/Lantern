<img src="assets/icon.svg" width="64" height="64" alt="Lantern">

# Lantern

[![CI](https://github.com/jasii/Lantern/actions/workflows/ci.yml/badge.svg)](https://github.com/jasii/Lantern/actions/workflows/ci.yml)
[![Docker](https://github.com/jasii/Lantern/actions/workflows/docker.yml/badge.svg)](https://github.com/jasii/Lantern/actions/workflows/docker.yml)
[![Latest Release](https://img.shields.io/github/v/release/jasii/Lantern?color=cc4015)](https://github.com/jasii/Lantern/releases/latest)
[![License: AGPL-3.0](https://img.shields.io/badge/License-AGPL--3.0-blue.svg)](LICENSE)
[![Discord](https://img.shields.io/badge/Discord-Join%20Community-5865F2?logo=discord&logoColor=white)](https://discord.gg/tstMve6N9z)

Open-source, self-hosted, family-controlled children's audiobook library and player: web app, Audiobookshelf-compatible API (for iOS & third-party apps), and native Android phone, tablet, Android Auto & Android TV app (`android/`).

**[Website & Screenshots](https://jasii.github.io/Lantern/)** · **[Download Android & TV APK](https://github.com/jasii/Lantern/releases/latest)** · **[Join Discord](https://discord.gg/tstMve6N9z)** · **[Support on Ko-fi](https://ko-fi.com/lololdev)**

Build audiobook cards from your own audio files, connect an existing Audiobookshelf server, import free public-domain audiobooks from LibriVox and the Internet Archive, follow podcasts, and manage curated shelves, quiet hours, daily listening limits, and NFC card playback for each child.

![Lantern Web Library](docs/screenshots/web-library-light.webp)

## Deploy

Prebuilt multi-arch (`amd64` & `arm64`) images are published to GitHub Container Registry:

- `ghcr.io/jasii/lantern:latest`
- `ghcr.io/jasii/lantern-ytdl:latest` (optional YouTube helper)

Download [`docker-compose.yml`](docker-compose.yml) and [`.env.example`](.env.example), copy `.env.example` to `.env`, set `JWT_SECRET`, `ADMIN_PASSWORD`, and `ADMIN_PIN`, then run:

```sh
docker compose up -d
```

*(To build locally from source instead, uncomment `build:` in `docker-compose.yml` and run `docker compose up -d --build`.)*

Open `http://your-server:8329` in your browser (or change `PORT` in `.env`). By default, data is stored in `./archives`, `./data`, and `./cache`. Set `ARCHIVES_PATH` and `APPDATA_PATH` in `.env` to place them elsewhere (for example on a NAS or Unraid host).

The container starts as root only to fix the ownership of `data`, `.cache`, and `archives`, then runs the app as `PUID:PGID` (default `99:100`). A folder that cannot be changed (read-only or a network share) only logs a warning.

Behind a reverse proxy, `TRUSTED_PROXIES` lists the proxy addresses or networks (comma separated) that may report the client address and https through `X-Forwarded-For` and `X-Forwarded-Proto`. Empty means `127.0.0.1,::1,172.16.0.0/12` and the container's own Docker gateway. Headers from anyone else are ignored, and the log warns once per address that sends them, so a wrong setting shows up there.

The Android APK is not in git. Put `app-debug.apk` in the data folder to serve it at `/app-debug.apk`.

### YouTube helper

The server admin can add audio from a YouTube link. A second container, `lantern-ytdl` (built from `ytdl/`), does the
downloading with yt-dlp. It has no published port and no access to the library; only the app talks to it, at `YTDL_URL`
(default `http://ytdl:8000`; set it empty to turn the feature off). The app runs without it. The image carries one pinned,
checksum-checked yt-dlp; newer releases are checked daily, tried first and kept in the `ytdl-data` volume, with one step
back. No cookies or JavaScript runtime are used. YouTube sometimes refuses for a while; downloads go one at a time and are
tried again. Its tests: `pytest ytdl/tests`.

## Web app

React and TypeScript, built with Vite, in `frontend/`. The Docker build compiles it; to run it outside Docker, build it first.

```sh
cd frontend
pnpm install
pnpm dev      # live reload; proxies the API to BACKEND_URL (default http://localhost:8000)
pnpm build    # type check, then build into frontend/dist
pnpm test
```

| Folder in `frontend/src` | Contents |
| --- | --- |
| `app/` | Sign-in gate, page layout, URL routing, library loading |
| `library/`, `player/`, `cards/`, `recap/`, `admin/` | One folder per area |
| `components/` | Header, menus, dialogs, mini player, icons |
| `lib/` | API calls, formatting, shared types |

## Card downloads

"Download .7z" gives the card file exactly as it was added. A card with edits made in Lantern (`hasEdits`) can also be
downloaded as a fresh copy with those edits. The stored file is never changed, and the copy is deleted an hour after it
is ready. Both need downloads to be turned on.

| Request | Effect |
| --- | --- |
| `GET /archives/{filename}` | The stored card file |
| `POST /api/cards/{slug}/edited-archive` `{}` | Start making a copy with the edits; answers `{"jobId": "..."}` |
| `GET /api/edited-archives/{jobId}` | Status and progress of the copy |
| `POST /api/edited-archives/{jobId}/cancel` | Stop making the copy, or delete the finished one |
| `GET /api/edited-archives/{jobId}/download` | The finished copy |

## API

See [docs/API.md](docs/API.md) for signing in, library, playback and offline requests, and the Audiobookshelf-compatible API.

## A note on how Lantern is built

Lantern is heavily developed with AI assistance. I'm a software engineer with a B.S. in Computer Science. I started building Lantern for my own toddler and as part of my portfolio, with the goal of making something genuinely useful that families can enjoy. Feedback, bug reports, and contributions are always welcome.

## License

Copyright (C) 2026 Lantern Contributors

Lantern is licensed under the [GNU Affero General Public License v3.0](LICENSE) (AGPL-3.0-only). You may use, change and share it. If you distribute it, or run a changed version that other people use over a network, you must offer those people the complete source code under the same license.
