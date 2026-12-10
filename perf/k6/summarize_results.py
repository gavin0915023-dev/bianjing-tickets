#!/usr/bin/env python3
import collections
import json
import os

BASE = os.path.abspath(os.path.join(os.path.dirname(__file__), "../results"))
master = json.load(open(os.path.join(BASE, "benchmark_master_report.json"), encoding="utf-8"))

print("=== BENCHMARK DETAILED SUMMARY ===")
for b in master["benchmarks"]:
    name = b["name"]
    sp = os.path.join(BASE, f"{name}_summary.json")
    tp = os.path.join(BASE, f"{name}_telemetry.json")
    summ = json.load(open(sp, encoding="utf-8")) if os.path.exists(sp) else {}
    tels = json.load(open(tp, encoding="utf-8")) if os.path.exists(tp) else []
    m = summ.get("metrics", {})
    dropped = m.get("dropped_iterations", {}).get("count", 0)
    lc_dur = m.get("lifecycle_duration_ms", {})
    q_reqs = m.get("query_requests", {}).get("count", 0)
    flt_503 = m.get("rush_503_degraded", {}).get("count", 0)
    flt_qok = m.get("query_ok", {}).get("count", 0)
    flt_qerr = m.get("query_err", {}).get("count", 0)

    max_app_cpu, max_mysql_cpu, max_redis_ops, max_mysql_conn, max_rmq_ready = 0.0, 0.0, 0, 0, 0
    max_app_mem, max_mysql_mem, max_redis_mem = "", "", ""
    for s in tels:
        d = s.get("docker", {})
        for k, v in d.items():
            try:
                c = float(v["cpu"].replace("%", ""))
            except Exception:
                c = 0.0
            if k.startswith("ticketing-app-") and c >= max_app_cpu:
                max_app_cpu = c
                max_app_mem = v["mem"]
            if k == "ticketing-mysql" and c >= max_mysql_cpu:
                max_mysql_cpu = c
                max_mysql_mem = v["mem"]
        my = s.get("mysql", {})
        max_mysql_conn = max(max_mysql_conn, int(my.get("Threads_connected", 0) or 0))
        rd = s.get("redis", {})
        max_redis_ops = max(max_redis_ops, int(rd.get("instantaneous_ops_per_sec", 0) or 0))
        if rd.get("used_memory_human"):
            max_redis_mem = rd["used_memory_human"]
        rq = s.get("rabbitmq", {}).get("ticket.order.create.queue", {})
        max_rmq_ready = max(max_rmq_ready, int(rq.get("ready", 0) or 0))

    db = b.get("dbDrain", {})
    print(
        f"{name} | reqs={b['totalRequests']} rps={b['actualRps']} drop={dropped} | "
        f"P50={b['p50Ms']} P95={b['p95Ms']} P99={b['p99Ms']} | "
        f"qReqs={q_reqs} qP99={b.get('queryP99Ms')} rP99={b.get('rushAcceptP99Ms')} lcP99={round(lc_dur.get('p(99)',0),2) if lc_dur else '-'} | "
        f"rushAcc={b['rushAcceptedCount']} soldOut={b['rushSoldOutCount']} pay={b['payCompletedCount']} "
        f"can={b['cancelCompletedCount']} rfd={b['refundCompletedCount']} bizRej={b['businessRejections']} "
        f"unexp={b['unexpectedErrors']}({b['unexpectedErrorRatePct']}%) flt503={flt_503} qOk={flt_qok} qErr={flt_qerr} | "
        f"dbPers={db.get('persistedOrders','-')}({db.get('dbPersistThroughputOrdersPerSec','-')} o/s, to={db.get('drainTimedOut','-')}) "
        f"viol={db.get('stockConservationViolations','-')} | "
        f"appCPU={max_app_cpu:.1f}%({max_app_mem}) myCPU={max_mysql_cpu:.1f}%({max_mysql_mem}) "
        f"myConn={max_mysql_conn} rdOps={max_redis_ops} rdMem={max_redis_mem} rmqMax={max_rmq_ready}"
    )

print("\n=== POST-BENCHMARK RECONCILIATION ===")
rec = master["postBenchmarkReconciliation"]
print({k: v for k, v in rec.items() if k != "issues"})
print("Issue breakdown:", dict(collections.Counter(i["issueType"] for i in rec.get("issues", []))))
