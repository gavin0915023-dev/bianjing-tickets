#!/usr/bin/env bash
set -euo pipefail
cd /mnt/d/scenic-ticketing-system

echo "=== [STAGE 0] Rebuilding app image & ensuring all 7 containers are running & healthy ==="
docker compose build app-1
docker compose up -d --force-recreate app-1 app-2 app-3 nginx
for i in $(seq 1 45); do
  unhealthy=$(docker ps --filter "name=ticketing-" --format "{{.Names}} {{.Status}}" | grep -vc "(healthy)" || true)
  if [ "$unhealthy" -eq 0 ]; then
    echo "All 7 containers are HEALTHY!"
    break
  fi
  sleep 2
done
docker exec ticketing-nginx nginx -s reload || true
sleep 2
docker ps --format "table {{.Names}}\t{{.Status}}"

echo ""
echo "=== [STAGE 1] Refreshing JWT tokens ==="
python3 -u perf/k6/gen_test_tokens.py

echo ""
echo "=== [STAGE 2] Re-running 10-Point Real Fault Injection, Concurrency & Backup/Restore Suite ==="
python3 -u ops/fault/run_fault_tests.py

echo ""
echo "=== [STAGE 3] Full k6 Load Testing Suite (Baselines, 1v3, 3x Hot Rush, 3x Mixed 70/20/10, Step, Soak, Fault-Load) ==="
python3 -u perf/k6/run_benchmarks.py

echo ""
echo "=== [DONE] ALL FAULT & BENCHMARK SUITES COMPLETED ==="
