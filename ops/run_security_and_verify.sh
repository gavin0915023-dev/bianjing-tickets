#!/usr/bin/env bash
set -euo pipefail
cd /mnt/d/scenic-ticketing-system
source .env

echo "=== 1. Ensuring all 7 containers are running & healthy ==="
docker compose up -d
for i in $(seq 1 40); do
  unhealthy=$(docker ps --filter "name=ticketing-" --format "{{.Names}} {{.Status}}" | grep -vc "(healthy)" || true)
  if [ "$unhealthy" -eq 0 ]; then break; fi
  sleep 2
done
docker exec ticketing-nginx nginx -s reload || true
sleep 1
docker ps --format "table {{.Names}}\t{{.Status}}"

docker exec -e MYSQL_PWD="$MYSQL_ROOT_PASSWORD" ticketing-mysql mysql -uroot -e \
  "SHOW VARIABLES WHERE Variable_name IN ('innodb_buffer_pool_size','max_connections','innodb_flush_log_at_trx_commit','sync_binlog');"

echo "=== 2. Running Live Security Audit & Dependency OSV CVE Check ==="
python3 ops/security/run_security_checks.py
