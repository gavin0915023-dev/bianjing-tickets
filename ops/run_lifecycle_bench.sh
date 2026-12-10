#!/usr/bin/env bash
set -euo pipefail
cd /mnt/d/scenic-ticketing-system

docker compose up -d >/dev/null 2>&1
for i in $(seq 1 40); do
  unhealthy=$(docker ps --filter "name=ticketing-" --format "{{.Names}} {{.Status}}" | grep -vc "(healthy)" || true)
  if [ "$unhealthy" -eq 0 ]; then break; fi
  sleep 2
done
docker exec ticketing-nginx nginx -s reload >/dev/null 2>&1 || true
sleep 1

python3 -u perf/k6/gen_test_tokens.py
python3 -u - <<'PYEOF'
import json, os, time, uuid, urllib.request
from perf.k6.run_benchmarks import load_env, create_session, run_k6, wait_drain_and_measure, LOCAL_OPENER, RESULTS_DIR, K6_DIR

env = load_env()
tok = json.load(open(os.path.join(K6_DIR, "tokens.json"), encoding="utf-8"))
admin_token = tok["adminToken"]

sids = [create_session(admin_token, 2000, f"LCP_{k}_{uuid.uuid4().hex[:4]}") for k in range(5)]
t0 = time.time()
rec = run_k6("07_mixed_70_20_10_full_lifecycle", "02_mixed_workload.js", {
    "BASE_URL": "http://nginx:80",
    "TOTAL_RPS": "500",
    "DURATION": "25s",
    "SESSION_IDS": ",".join(str(x) for x in sids),
    "RUN_TAG": f"lcp_{uuid.uuid4().hex[:4]}",
}, env)
rec["dbDrain"] = wait_drain_and_measure(env, sids, t0)

req = urllib.request.Request(
    "http://127.0.0.1:8080/api/v1/admin/reconciliation/run?autoRepair=true",
    headers={"Authorization": f"Bearer {admin_token}"},
    method="POST",
)
with LOCAL_OPENER.open(req, timeout=30) as resp:
    recon = json.loads(resp.read().decode("utf-8"))["data"]

out_path = os.path.join(RESULTS_DIR, "07_mixed_full_lifecycle_report.json")
with open(out_path, "w", encoding="utf-8") as f:
    json.dump({"benchmark": rec, "reconciliation": recon}, f, indent=2, ensure_ascii=False)
print("LIFECYCLE_REPORT:", json.dumps(rec, ensure_ascii=False))
print("RECON_CLEAN:", recon.get("status"), "found=", recon.get("issuesFound"), "repaired=", recon.get("issuesRepaired"))
PYEOF
