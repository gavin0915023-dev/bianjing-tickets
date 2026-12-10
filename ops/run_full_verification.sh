#!/usr/bin/env bash
set -euo pipefail

cd /mnt/d/scenic-ticketing-system

echo "=== [STAGE 0] Rebuilding hardened app image & ensuring 7-container cluster is healthy ==="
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
echo "=== [STAGE 1] Verifying 100k Users + 1M Orders & Regenerating Fresh Tokens ==="
python3 -u perf/k6/gen_test_tokens.py

echo ""
echo "=== [STAGE 2] Live Security Audit & Dependency OSV CVE Check ==="
python3 -u ops/security/run_security_checks.py

echo ""
echo "=== [STAGE 3] Real Fault Injection, Concurrency & Backup/Restore Verification ==="
python3 -u ops/fault/run_fault_tests.py

echo ""
echo "=== [STAGE 4] Full k6 Load Testing Suite (Baselines, 3x Repeats, 1v3, Step, Soak, Fault-Load) ==="
python3 -u perf/k6/run_benchmarks.py

echo ""
echo "=== [ALL VERIFICATION STAGES COMPLETE] ==="
