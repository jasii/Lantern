#!/bin/sh
# Starts as root only to fix the ownership of the folders the app writes to, then drops to PUID:PGID
# (Unraid's defaults: 99:100). When the container is already started as another user, it just runs the app.
set -u

if [ "$(id -u)" != "0" ]; then
    exec "$@"
fi

PUID="${PUID:-99}"
PGID="${PGID:-100}"
case "$PUID$PGID" in
    *[!0-9]*|"") echo "[entrypoint] PUID and PGID must be numbers (got PUID=$PUID PGID=$PGID)" >&2; exit 1 ;;
esac

# Libraries that look for a home folder need one this user can write to.
export HOME="${LANTERN_HOME:-/tmp/lantern-home}"
mkdir -p "$HOME" && chown "$PUID:$PGID" "$HOME" 2>/dev/null

mkdir -p "${DATA_DIR:-/app/data}" "${CACHE_DIR:-/app/.cache}" "${AUDIO_TMP_DIR:-/tmp/lantern_audio_cache}" 2>/dev/null

# Only entries with the wrong owner are touched, so a restart on a big library is quick. A folder that cannot
# be changed (read-only, a network share) is a warning, not a crash.
for dir in "${DATA_DIR:-/app/data}" "${CACHE_DIR:-/app/.cache}" "${ARCHIVES_DIR:-/app/archives}" "${AUDIO_TMP_DIR:-/tmp/lantern_audio_cache}"; do
    [ -e "$dir" ] || continue
    if ! find "$dir" ! \( -uid "$PUID" -a -gid "$PGID" \) -exec chown -h "$PUID:$PGID" {} + 2>/dev/null; then
        echo "[entrypoint] warning: could not change the owner of everything in $dir; the app may not be able to write there" >&2
    fi
done

exec setpriv --reuid "$PUID" --regid "$PGID" --clear-groups "$@"
