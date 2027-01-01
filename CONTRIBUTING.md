# Contributing to Lantern

Thanks for your interest in contributing to Lantern! Bug reports, pull requests, translations, and ideas are always welcome. If you have questions before starting, feel free to hop into the [Lantern Discord](https://discord.gg/tstMve6N9z).

## Running locally

### Backend (FastAPI + SQLite)

Requires Python 3.11+, `ffmpeg`, and `bsdtar` (`libarchive-tools`) or `7z`.

```sh
python3 -m venv .venv
source .venv/bin/activate
pip install -r backend/requirements.txt pytest
pytest backend/tests
```

To run the server locally:

```sh
ADMIN_PASSWORD="dev-password" ADMIN_PIN="1234" uvicorn backend.main:app --reload --port 8329
```

### Web App (React + TypeScript + Vite)

Requires Node 22+ and pnpm.

```sh
cd frontend
pnpm install
pnpm typecheck
pnpm test
pnpm dev      # proxies /api to BACKEND_URL (default http://localhost:8000)
```

### Optional YouTube Helper

```sh
pytest ytdl/tests
```

### Android & Android TV App (Kotlin + Jetpack Compose)

Requires JDK 17 and the Android SDK (compileSdk 36).

```sh
cd android
./gradlew testDebugUnitTest
./gradlew assembleDebug
```

## Pull Request Tips

- Keep PRs focused on one bug fix or feature.
- Run the relevant test suite (`pytest`, `pnpm test`, `./gradlew testDebugUnitTest`) before opening a PR.
- Never commit `.env` files, personal media archives, or copyrighted artwork/audio—use public-domain or original sample assets in tests and docs.
