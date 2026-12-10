#!/usr/bin/env python3
"""
Master k6 Benchmark & Telemetry Orchestrator.
Runs inside WSL against live Docker Compose stack on network `ticketing-net` (zero Windows proxy overhead).
Captures raw k6 JSON summaries, 3x repeats on key tests, single vs 3-instance comparison,
CPU/RAM via docker stats, MySQL connections, Redis ops/mem, RabbitMQ queue depth,
DB persistence throughput, and post-test data consistency verification.
"""
import datetime
import json
import os
import subprocess
import sys
import threading
import time
import urllib.request
import uuid

ROOT_DIR = os.path.abspath(os.path.join(os.path.dirname(__file__), "../.."))
RESULTS_DIR = os.path.join(ROOT_DIR, "perf", "results")
K6_DIR = os.path.join(ROOT_DIR, "perf", "k6")
LOCAL_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def load_env():
    env = {}
    with open(os.path.join(ROOT_DIR, ".env"), "r", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            k, v = line.split("=", 1)
            env[k.strip()] = v.strip()
    return env


def mysql_query(env, sql):
    return subprocess.check_output([
        "docker", "exec", "-e", f"MYSQL_PWD={env['MYSQL_ROOT_PASSWORD']}",
        "ticketing-mysql", "mysql", "-uroot", "-N", "-B", env.get("MYSQL_DB", "scenic_ticketing"),
        "-e", sql
    ], text=True).strip()


def redis_info(env):
    out = subprocess.check_output([
        "docker", "exec", "-e", f"REDISCLI_AUTH={env['REDIS_PASSWORD']}",
        "ticketing-redis", "redis-cli", "INFO", "stats", "memory", "clients"
    ], text=True)
    info = {}
    for line in out.splitlines():
        if ":" in line and not line.startswith("#"):
            k, v = line.split(":", 1)
            if k in ("instantaneous_ops_per_sec", "total_commands_processed", "used_memory_human", "connected_clients"):
                info[k] = v.strip()
    return info


def rabbitmq_queues():
    out = subprocess.check_output([
        "docker", "exec", "ticketing-rabbitmq", "rabbitmqctl", "list_queues", "-q", "--no-table-headers",
        "name", "messages_ready", "messages_unacknowledged"
    ], text=True)
    q = {}
    for line in out.splitlines():
        parts = line.split()
        if len(parts) >= 3 and parts[1].isdigit() and parts[2].isdigit():
            q[parts[0]] = {"ready": int(parts[1]), "unacked": int(parts[2])}
    return q


def mysql_metrics(env):
    out = mysql_query(env, "SHOW GLOBAL STATUS WHERE Variable_name IN ('Threads_connected','Threads_running','Questions','Innodb_rows_inserted');")
    m = {}
    for line in out.splitlines():
        parts = line.split("\t")
        if len(parts) == 2:
            m[parts[0]] = parts[1]
    return m


def docker_stats_snapshot():
    out = subprocess.check_output([
        "docker", "stats", "--no-stream", "--format",
        "{{.Name}}|{{.CPUPerc}}|{{.MemUsage}}|{{.MemPerc}}"
    ], text=True).strip()
    stats = {}
    for line in out.splitlines():
        parts = line.split("|")
        if len(parts) == 4 and parts[0].startswith("ticketing-"):
            stats[parts[0]] = {"cpu": parts[1], "mem": parts[2], "memPct": parts[3]}
    return stats


def sample_telemetry(env, stop_evt, samples):
    while not stop_evt.is_set():
        try:
            samples.append({
                "ts": datetime.datetime.now().isoformat(),
                "docker": docker_stats_snapshot(),
                "mysql": mysql_metrics(env),
                "redis": redis_info(env),
                "rabbitmq": rabbitmq_queues(),
            })
        except Exception as ex:
            samples.append({"ts": datetime.datetime.now().isoformat(), "error": str(ex)})
        stop_evt.wait(4.0)


def create_session(admin_token, stock, slot_code):
    vdate = (datetime.date.today() + datetime.timedelta(days=20)).isoformat()
    req = urllib.request.Request(
        "http://127.0.0.1:8080/api/v1/admin/sessions",
        data=json.dumps({
            "spotId": 1, "ticketTypeId": 1, "visitDate": vdate, "slotCode": slot_code,
            "startTime": "08:00:00", "endTime": "18:00:00", "basePriceCents": 6000, "totalStock": stock
        }).encode("utf-8"),
        headers={"Content-Type": "application/json", "Authorization": f"Bearer {admin_token}"},
        method="POST",
    )
    with LOCAL_OPENER.open(req, timeout=10) as resp:
        return json.loads(resp.read().decode("utf-8"))["data"]["id"]


def wait_drain_and_measure(env, session_ids, start_time, max_wait_sec=180):
    deadline = time.time() + max_wait_sec
    timed_out = False
    while True:
        qs = rabbitmq_queues()
        q = qs.get("ticket.order.create.queue", {"ready": 0, "unacked": 0})
        if q["ready"] == 0 and q["unacked"] == 0:
            break
        if time.time() > deadline:
            timed_out = True
            break
        time.sleep(0.4)
    drain_elapsed = max(0.1, time.time() - start_time)
    sids_str = ",".join(str(x) for x in session_ids)
    persisted = int(mysql_query(env, f"SELECT COUNT(*) FROM ticket_orders WHERE session_id IN ({sids_str}) AND status <> 'FAILED';"))
    violations = int(mysql_query(env, f"""
        SELECT COUNT(*) FROM ticket_sessions
        WHERE id IN ({sids_str})
          AND (available_stock + reserved_stock + sold_stock <> total_stock OR available_stock < 0 OR reserved_stock < 0 OR sold_stock < 0);
    """))
    row_details = mysql_query(env, f"SELECT id, total_stock, available_stock, reserved_stock, sold_stock FROM ticket_sessions WHERE id IN ({sids_str});")
    qs_end = rabbitmq_queues()
    return {
        "drainElapsedSec": round(drain_elapsed, 2),
        "drainTimedOut": timed_out,
        "remainingQueue": qs_end.get("ticket.order.create.queue", {}),
        "persistedOrders": persisted,
        "dbPersistThroughputOrdersPerSec": round(persisted / drain_elapsed, 1),
        "stockConservationViolations": violations,
        "sessionRows": row_details.splitlines(),
    }


def run_k6(name, script_name, env_vars, env):
    summary_host_path = os.path.join(RESULTS_DIR, f"{name}_summary.json")
    summary_container_path = f"/results/{name}_summary.json"
    cmd = [
        "docker", "run", "--rm",
        "--network", "ticketing-net",
        "-v", f"{K6_DIR}:/scripts:ro",
        "-v", f"{RESULTS_DIR}:/results",
        "-w", "/scripts",
    ]
    for k, v in env_vars.items():
        cmd += ["-e", f"{k}={v}"]
    cmd += [
        "grafana/k6:latest", "run",
        "--summary-trend-stats", "avg,min,med,max,p(90),p(95),p(99)",
        "--summary-export", summary_container_path,
        f"/scripts/{script_name}",
    ]

    samples = []
    stop_evt = threading.Event()
    sampler = threading.Thread(target=sample_telemetry, args=(env, stop_evt, samples), daemon=True)
    sampler.start()

    t0 = time.time()
    proc = subprocess.run(cmd, capture_output=True, text=True)
    elapsed = round(time.time() - t0, 2)
    stop_evt.set()
    sampler.join(timeout=5)

    with open(os.path.join(RESULTS_DIR, f"{name}_stdout.log"), "w", encoding="utf-8") as f:
        f.write(proc.stdout + "\n--- STDERR ---\n" + proc.stderr)
    with open(os.path.join(RESULTS_DIR, f"{name}_telemetry.json"), "w", encoding="utf-8") as f:
        json.dump(samples, f, indent=2)

    summary = {}
    if os.path.exists(summary_host_path):
        with open(summary_host_path, "r", encoding="utf-8") as f:
            summary = json.load(f)

    m = summary.get("metrics", {})
    http_reqs = m.get("http_reqs", {})
    http_dur = m.get("http_req_duration", {})
    q_dur = m.get("query_duration_ms", http_dur)
    r_dur = m.get("rush_accept_duration_ms", http_dur)
    unexp = m.get("unexpected_errors", {}).get("count", 0)
    biz_rej = m.get("business_rejections", {}).get("count", 0) + m.get("rush_sold_out", {}).get("count", 0)

    record = {
        "name": name,
        "script": script_name,
        "exitCode": proc.returncode,
        "elapsedSec": elapsed,
        "totalRequests": http_reqs.get("count", 0),
        "actualRps": round(http_reqs.get("rate", 0.0), 1),
        "p50Ms": round(http_dur.get("med", 0.0), 2),
        "p95Ms": round(http_dur.get("p(95)", 0.0), 2),
        "p99Ms": round(http_dur.get("p(99)", 0.0), 2),
        "queryP99Ms": round(q_dur.get("p(99)", 0.0), 2) if "query_duration_ms" in m else None,
        "rushAcceptP99Ms": round(r_dur.get("p(99)", 0.0), 2) if "rush_accept_duration_ms" in m else None,
        "rushAcceptedCount": m.get("rush_accepted", {}).get("count", 0),
        "rushSoldOutCount": m.get("rush_sold_out", {}).get("count", 0),
        "payCompletedCount": m.get("payment_completed", {}).get("count", 0),
        "cancelCompletedCount": m.get("cancel_completed", {}).get("count", 0),
        "refundCompletedCount": m.get("refund_completed", {}).get("count", 0),
        "unexpectedErrors": unexp,
        "unexpectedErrorRatePct": round((unexp / max(1, http_reqs.get("count", 1))) * 100.0, 4),
        "businessRejections": biz_rej,
        "telemetrySamples": len(samples),
    }
    print(f"[BENCH] {name}: RPS={record['actualRps']} P50={record['p50Ms']}ms P95={record['p95Ms']}ms P99={record['p99Ms']}ms unexpErr={unexp} ({record['unexpectedErrorRatePct']}%)")
    return record


def main():
    os.makedirs(RESULTS_DIR, exist_ok=True)
    env = load_env()
    with open(os.path.join(K6_DIR, "tokens.json"), "r", encoding="utf-8") as f:
        tok_data = json.load(f)
    admin_token = tok_data["adminToken"]

    all_reports = []

    # 0. Brief 6-second JIT warmup across all 3 replicas (not recorded in benchmark tables)
    print("\n=== [0/6] Warming up JIT & connection pools across all 3 replicas ===")
    run_k6("00_warmup_ignored", "01_single_endpoint_baseline.js",
           {"BASE_URL": "http://nginx:80", "ENDPOINT": "sessions", "TARGET_RPS": "1000", "DURATION": "6s", "PRE_VUS": "60", "MAX_VUS": "120"}, env)

    # 1. Single-Endpoint Baselines (3-replica via nginx:80) + Single-Instance vs 3-Instance comparison (nginx:81 vs nginx:80)
    print("\n=== [1/6] Single-Endpoint Baselines & Single-vs-3-Replica Comparison ===")
    all_reports.append(run_k6("01a_baseline_spots_3inst", "01_single_endpoint_baseline.js",
                              {"BASE_URL": "http://nginx:80", "ENDPOINT": "spots", "TARGET_RPS": "5000", "DURATION": "15s", "PRE_VUS": "200", "MAX_VUS": "600"}, env))
    all_reports.append(run_k6("01b_baseline_sessions_1inst", "01_single_endpoint_baseline.js",
                              {"BASE_URL": "http://nginx:81", "ENDPOINT": "sessions", "TARGET_RPS": "5000", "DURATION": "15s", "PRE_VUS": "200", "MAX_VUS": "600"}, env))
    all_reports.append(run_k6("01c_baseline_sessions_3inst", "01_single_endpoint_baseline.js",
                              {"BASE_URL": "http://nginx:80", "ENDPOINT": "sessions", "TARGET_RPS": "5000", "DURATION": "15s", "PRE_VUS": "200", "MAX_VUS": "600"}, env))
    all_reports.append(run_k6("01d_baseline_orders_1M_table_3inst", "01_single_endpoint_baseline.js",
                              {"BASE_URL": "http://nginx:80", "ENDPOINT": "orders", "TARGET_RPS": "1500", "DURATION": "15s", "PRE_VUS": "120", "MAX_VUS": "400"}, env))

    # Rush baseline: 1-instance vs 3-instance (5,000 real stock each so 202 + 409 both exercised & drain stays bounded)
    sid_r1 = create_session(admin_token, 5000, f"BR1_{uuid.uuid4().hex[:5]}")
    t_r1 = time.time()
    rec_r1 = run_k6("01e_baseline_rush_1inst", "01_single_endpoint_baseline.js",
                    {"BASE_URL": "http://nginx:81", "ENDPOINT": "rush", "SESSION_ID": str(sid_r1), "TARGET_RPS": "2000", "DURATION": "10s", "PRE_VUS": "150", "MAX_VUS": "450", "RUN_TAG": f"r1_{uuid.uuid4().hex[:4]}"}, env)
    rec_r1["dbDrain"] = wait_drain_and_measure(env, [sid_r1], t_r1)
    all_reports.append(rec_r1)

    sid_r3 = create_session(admin_token, 5000, f"BR3_{uuid.uuid4().hex[:5]}")
    t_r3 = time.time()
    rec_r3 = run_k6("01f_baseline_rush_3inst", "01_single_endpoint_baseline.js",
                    {"BASE_URL": "http://nginx:80", "ENDPOINT": "rush", "SESSION_ID": str(sid_r3), "TARGET_RPS": "2000", "DURATION": "10s", "PRE_VUS": "150", "MAX_VUS": "450", "RUN_TAG": f"r3_{uuid.uuid4().hex[:4]}"}, env)
    rec_r3["dbDrain"] = wait_drain_and_measure(env, [sid_r3], t_r3)
    all_reports.append(rec_r3)

    # 2. Hot-Stock Flash-Sale Contention Test (1,000 RPS target, 3x REPEATED!)
    print("\n=== [2/6] Hot-Stock Flash-Sale Contention (1,000+ RPS, 3x Repeats) ===")
    for run_idx in range(1, 4):
        hot_sid = create_session(admin_token, 3000, f"HOT{run_idx}_{uuid.uuid4().hex[:5]}")
        t0 = time.time()
        rec = run_k6(f"02_hot_rush_1000rps_run{run_idx}", "03_hot_rush_sale.js", {
            "BASE_URL": "http://nginx:80",
            "HOT_SESSION_ID": str(hot_sid),
            "TARGET_RPS": "1000",
            "DURATION": "12s",
            "RUN_TAG": f"hot{run_idx}_{uuid.uuid4().hex[:4]}",
        }, env)
        rec["dbDrain"] = wait_drain_and_measure(env, [hot_sid], t0)
        print(f"    -> Drain run{run_idx}: persisted={rec['dbDrain']['persistedOrders']} ({rec['dbDrain']['dbPersistThroughputOrdersPerSec']} ord/s), violations={rec['dbDrain']['stockConservationViolations']}")
        all_reports.append(rec)

    # 3. Mixed Business Workload 70/20/10 (3x REPEATED!)
    print("\n=== [3/6] Mixed Business Workload 70/20/10 (3x Repeats) ===")
    for run_idx in range(1, 4):
        sids = [create_session(admin_token, 2000, f"MX{run_idx}_{k}_{uuid.uuid4().hex[:4]}") for k in range(5)]
        t0 = time.time()
        rec = run_k6(f"03_mixed_70_20_10_run{run_idx}", "02_mixed_workload.js", {
            "BASE_URL": "http://nginx:80",
            "TOTAL_RPS": "1500",
            "DURATION": "20s",
            "SESSION_IDS": ",".join(str(x) for x in sids),
            "RUN_TAG": f"mix{run_idx}_{uuid.uuid4().hex[:4]}",
        }, env)
        rec["dbDrain"] = wait_drain_and_measure(env, sids, t0)
        print(f"    -> Drain run{run_idx}: persisted={rec['dbDrain']['persistedOrders']} ({rec['dbDrain']['dbPersistThroughputOrdersPerSec']} ord/s), violations={rec['dbDrain']['stockConservationViolations']}")
        all_reports.append(rec)

    # 4. Stepped Ramp-Up Test (500 -> 10,000 RPS to discover real hardware saturation ceiling)
    print("\n=== [4/6] Stepped Ramp-Up Test (500 -> 10,000 RPS) ===")
    step_sids = [create_session(admin_token, 2000, f"STP_{k}_{uuid.uuid4().hex[:4]}") for k in range(5)]
    t0 = time.time()
    rec_step = run_k6("04_step_ramp_to_10000rps", "04_step_ramp.js", {
        "BASE_URL": "http://nginx:80",
        "SESSION_IDS": ",".join(str(x) for x in step_sids),
        "RUN_TAG": f"stp_{uuid.uuid4().hex[:4]}",
    }, env)
    rec_step["dbDrain"] = wait_drain_and_measure(env, step_sids, t0)
    all_reports.append(rec_step)

    # 5. Sustained Stability (Soak) Test (90s continuous mixed 70/20/10 load)
    print("\n=== [5/6] Sustained Stability Soak Test (90s) ===")
    soak_sids = [create_session(admin_token, 4000, f"SOK_{k}_{uuid.uuid4().hex[:4]}") for k in range(5)]
    t0 = time.time()
    rec_soak = run_k6("05_soak_stability_90s", "02_mixed_workload.js", {
        "BASE_URL": "http://nginx:80",
        "TOTAL_RPS": "1000",
        "DURATION": "90s",
        "SESSION_IDS": ",".join(str(x) for x in soak_sids),
        "RUN_TAG": f"soak_{uuid.uuid4().hex[:4]}",
    }, env)
    rec_soak["dbDrain"] = wait_drain_and_measure(env, soak_sids, t0)
    all_reports.append(rec_soak)

    # 6. Fault-Recovery Load Test (k6 traffic WHILE killing app-2 and restarting Redis!)
    print("\n=== [6/6] Fault-Recovery Under Load (Kill app-2 + Restart Redis mid-test) ===")
    flt_sid = create_session(admin_token, 5000, f"FLTL_{uuid.uuid4().hex[:5]}")

    def inject_mid_load_faults():
        time.sleep(8)
        print("    [inject] Hard-killing ticketing-app-2 during live k6 load...")
        subprocess.run(["docker", "kill", "-s", "KILL", "ticketing-app-2"], capture_output=True)
        time.sleep(10)
        print("    [inject] Restarting ticketing-app-2 and restarting ticketing-redis...")
        subprocess.run(["docker", "start", "ticketing-app-2"], capture_output=True)
        subprocess.run(["docker", "restart", "ticketing-redis"], capture_output=True)

    fault_thread = threading.Thread(target=inject_mid_load_faults, daemon=True)
    fault_thread.start()
    t0 = time.time()
    rec_flt = run_k6("06_fault_recovery_under_load", "06_fault_recovery_load.js", {
        "BASE_URL": "http://nginx:80",
        "SESSION_ID": str(flt_sid),
        "RATE": "250",
        "DURATION": "35s",
        "RUN_TAG": f"fltl_{uuid.uuid4().hex[:4]}",
    }, env)
    fault_thread.join(timeout=15)
    # Wait for app-2 and redis healthy
    for cname in ("ticketing-redis", "ticketing-app-2"):
        for _ in range(30):
            st = subprocess.check_output(["docker", "inspect", "-f", "{{.State.Health.Status}}", cname], text=True).strip()
            if st == "healthy":
                break
            time.sleep(1)
    rec_flt["dbDrain"] = wait_drain_and_measure(env, [flt_sid], t0)
    all_reports.append(rec_flt)

    # Trigger final admin reconciliation to verify zero unresolved issues after ALL benchmarks!
    req = urllib.request.Request(
        "http://127.0.0.1:8080/api/v1/admin/reconciliation/run?autoRepair=true",
        headers={"Authorization": f"Bearer {admin_token}"},
        method="POST",
    )
    with LOCAL_OPENER.open(req, timeout=30) as resp:
        recon_data = json.loads(resp.read().decode("utf-8"))["data"]

    master_output = {
        "generatedAt": datetime.datetime.now().isoformat(),
        "benchmarks": all_reports,
        "postBenchmarkReconciliation": recon_data,
    }
    out_path = os.path.join(RESULTS_DIR, "benchmark_master_report.json")
    with open(out_path, "w", encoding="utf-8") as f:
        json.dump(master_output, f, indent=2, ensure_ascii=False)
    print(f"\n[BENCH] ALL BENCHMARKS COMPLETED. Master report saved to {out_path}")
    print(f"[BENCH] Post-benchmark reconciliation: status={recon_data.get('status')} found={recon_data.get('issuesFound')} repaired={recon_data.get('issuesRepaired')}")


if __name__ == "__main__":
    main()
