#!/usr/bin/env bash
set -euo pipefail

# Consistent online MySQL 8.4 backup with --single-transaction, binlog coordinates, gzip, and SHA-256 verification.
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/../.." && pwd)"
source "$ROOT_DIR/.env"

BACKUP_DIR="$ROOT_DIR/backups"
mkdir -p "$BACKUP_DIR"

TS="$(date +%Y%m%d_%H%M%S)"
OUT_FILE="$BACKUP_DIR/${MYSQL_DB}_${TS}.sql.gz"
SHA_FILE="${OUT_FILE}.sha256"

echo "[backup] Starting online consistent mysqldump for database '$MYSQL_DB'..."
docker exec -e MYSQL_PWD="$MYSQL_ROOT_PASSWORD" ticketing-mysql \
  mysqldump -uroot \
    --single-transaction \
    --quick \
    --routines \
    --triggers \
    --events \
    --source-data=2 \
    --databases "$MYSQL_DB" | gzip -c > "$OUT_FILE"

(cd "$BACKUP_DIR" && sha256sum "$(basename "$OUT_FILE")" > "$(basename "$SHA_FILE")")
SIZE_BYTES=$(stat -c%s "$OUT_FILE")
echo "[backup] Completed: $OUT_FILE (${SIZE_BYTES} bytes)"
echo "[backup] Checksum:  $(cat "$SHA_FILE")"
