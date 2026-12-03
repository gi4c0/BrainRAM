#!/usr/bin/env bash
# Nightly backup of Postgres and the blob store. Run from the backend directory,
# e.g. cron: 30 3 * * * cd /srv/brainram/backend && deploy/backup.sh /srv/backups
set -euo pipefail
dest=${1:?usage: backup.sh <backup-dir>}
keep_days=${KEEP_DAYS:-14}
stamp=$(date +%Y%m%d-%H%M%S)
mkdir -p "$dest"

docker compose exec -T db pg_dump -U brainram -Fc brainram > "$dest/db-$stamp.dump"
# Blobs are immutable and content-addressed, so a tarball of the volume is consistent.
docker compose run --rm -T --no-deps --user root -v "$(realpath "$dest")":/backup --entrypoint tar server \
  -czf "/backup/blobs-$stamp.tar.gz" -C /data blobs

find "$dest" -name 'db-*.dump' -mtime +"$keep_days" -delete
find "$dest" -name 'blobs-*.tar.gz' -mtime +"$keep_days" -delete
echo "backup written: $dest/*-$stamp.*"
