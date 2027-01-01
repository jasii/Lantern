FROM python:3.11-slim

RUN apt-get update && apt-get install -y --no-install-recommends ffmpeg && rm -rf /var/lib/apt/lists/*

# The fallback yt-dlp: a pinned release, checked against its checksum. Newer ones are downloaded into /data at run time.
ARG YTDLP_VERSION=2026.12.12
ARG YTDLP_SHA256=64dc23fcd1838b1c085d20b4e60c63add7d8847f93348f58f28dc91ddf9a07cf
ADD https://github.com/yt-dlp/yt-dlp/releases/download/${YTDLP_VERSION}/yt-dlp /app/bundled/yt-dlp
RUN echo "${YTDLP_SHA256}  /app/bundled/yt-dlp" | sha256sum -c - && chmod 0755 /app /app/bundled && chmod 0444 /app/bundled/yt-dlp

COPY links.py runner.py listing.py jobs.py updates.py server.py /app/

# A named volume takes its owner from the folder in the image.
RUN useradd --system --uid 10001 --no-create-home ytdl && mkdir /data && chown ytdl /data

USER ytdl
WORKDIR /app
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1
EXPOSE 8000
HEALTHCHECK --interval=30s --timeout=5s --start-period=30s \
    CMD python -c "import urllib.request; urllib.request.urlopen('http://127.0.0.1:8000/health', timeout=4)"
CMD ["python", "server.py"]
