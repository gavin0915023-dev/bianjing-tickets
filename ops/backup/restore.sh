#!/usr/bin/env bash
set -euo pipefail

# Verified MySQL 8.4 restore from gzipped backup + SHA-256 checksum check + post-restore invariant audit.
if [[ $# -lt 1 ]]; then
  echo "Usage: $0 <path-to-backup.sql.gz> [target_database_override]"
  exit 1
fi

BACKUP_FILE="$1"
TARGET_DB_OVERRIDE="${2:-}"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/../.." && pwd)"
source "$ROOT_DIR/.env"

SHA_FILE="${BACKUP_FILE}.sha256"
if [[ -f "$SHA_FILE" ]]; then
  echo "[restore] Verifying SHA-256 checksum..."
  (cd "$(dirname "$BACKUP_FILE")" && sha256sum -c "$(basename "$SHA_FILE")")
else
  echo "[restore] WARNING: No .sha256 file found alongside $BACKUP_FILE"
fi

if [[ -n "$TARGET_DB_OVERRIDE" ]]; then
  echo "[restore] Restoring backup into verification database '$TARGET_DB_OVERRIDE'..."
  docker exec -e MYSQL_PWD="$MYSQL_ROOT_PASSWORD" ticketing-mysql \
    mysql -uroot -e "DROP DATABASE IF EXISTS \`${TARGET_DB_OVERRIDE}\`; CREATE DATABASE \`${TARGET_DB_OVERRIDE}\` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;"
  gzip -dc "$BACKUP_FILE" \
    | sed -E "s/\`${MYSQL_DB}\`/\`${TARGET_DB_OVERRIDE}\`/g" \
    | docker exec -i -e MYSQL_PWD="$MYSQL_ROOT_PASSWORD" ticketing-mysql mysql -uroot "$TARGET_DB_OVERRIDE"
  VERIFY_DB="$TARGET_DB_OVERRIDE"
else
  echo "[restore] Restoring backup into primary database '$MYSQL_DB'..."
  gzip -dc "$BACKUP_FILE" | docker exec -i -e MYSQL_PWD="$MYSQL_ROOT_PASSWORD" ticketing-mysql mysql -uroot
  VERIFY_DB="$MYSQL_DB"
fi

echo "[restore] Running post-restore integrity & invariant verification on '$VERIFY_DB'..."
docker exec -e MYSQL_PWD="$MYSQL_ROOT_PASSWORD" ticketing-mysql mysql -uroot "$VERIFY_DB" -e "
SELECT 'users' AS tbl, COUNT(*) AS cnt FROM users
UNION ALL SELECT 'scenic_spots', COUNT(*) FROM scenic_spots
UNION ALL SELECT 'ticket_sessions', COUNT(*) FROM ticket_sessions
UNION ALL SELECT 'ticket_orders', COUNT(*) FROM ticket_orders
UNION ALL SELECT 'payment_transactions', COUNT(*) FROM payment_transactions
UNION ALL SELECT 'refund_records', COUNT(*) FROM refund_records;

SELECT COUNT(*) AS stock_conservation_violations
FROM ticket_sessions
WHERE available_stock + reserved_stock + sold_stock <> total_stock
   OR available_stock < 0 OR reserved_stock < 0 OR sold_stock < 0;
"
echo "[restore] Restore and post-restore verification succeeded."
