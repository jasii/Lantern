FROM node:22-slim AS web

WORKDIR /web
RUN npm install -g pnpm@12.16.1
COPY frontend/package.json frontend/pnpm-*.yaml ./
RUN pnpm install --frozen-lockfile
COPY frontend ./
RUN pnpm build

FROM python:3.15-slim

RUN apt-get update && apt-get install -y --no-install-recommends \
    libarchive-tools \
    7zip \
    ffmpeg \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /app

COPY backend/requirements.txt /app/backend/requirements.txt
RUN pip install --no-cache-dir -r /app/backend/requirements.txt

COPY backend /app/backend
COPY --from=web /web/dist /app/frontend/dist
COPY assets /app/assets

COPY docker-entrypoint.sh /usr/local/bin/docker-entrypoint.sh

RUN mkdir -p /app/archives /app/.cache /app/data /tmp/lantern_audio_cache \
    && chmod +x /usr/local/bin/docker-entrypoint.sh

# The entrypoint fixes folder ownership as root, then runs the app as PUID:PGID (default 99:100, Unraid's).
ENV PUID=99 PGID=100

EXPOSE 8000

ENTRYPOINT ["/usr/local/bin/docker-entrypoint.sh"]

CMD ["uvicorn", "backend.main:app", "--host", "0.0.0.0", "--port", "8000", "--no-proxy-headers"]
