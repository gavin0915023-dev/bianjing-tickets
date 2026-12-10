#!/usr/bin/env bash
set -euo pipefail
unset http_proxy https_proxy all_proxy HTTP_PROXY HTTPS_PROXY ALL_PROXY

cd /mnt/d/scenic-ticketing-system

echo "=== Waiting for all 7 containers to become healthy ==="
for i in $(seq 1 45); do
  unhealthy=$(docker ps --filter "name=ticketing-" --format "{{.Names}} {{.Status}}" | grep -vc "(healthy)" || true)
  if [ "$unhealthy" -eq 0 ]; then
    echo "All 7 containers are HEALTHY!"
    break
  fi
  sleep 2
done
docker ps --format "table {{.Names}}\t{{.Status}}"

echo "=== Verifying Nginx + 3-Replica Load Balancing ==="
for i in 1 2 3 4 5 6; do
  curl --noproxy "*" -sS -D - -o /dev/null http://127.0.0.1:8080/api/v1/spots | grep -iE "HTTP/|X-App-Instance|X-Upstream-Addr"
done

echo "=== Exporting Live OpenAPI 3.0 Spec ==="
mkdir -p docs
curl --noproxy "*" -sS http://127.0.0.1:8080/v3/api-docs -o docs/OPENAPI.json
ls -lh docs/OPENAPI.json

echo "=== Seeding 100,000 Users + 1,000,000 Historical Orders ==="
python3 ops/seed/seed_scale_data.py --users 100000 --orders 1000000 --env .env

echo "=== Generating Real Load Test JWT Pool ==="
python3 perf/k6/gen_test_tokens.py
