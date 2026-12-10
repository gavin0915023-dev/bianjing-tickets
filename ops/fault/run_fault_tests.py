#!/usr/bin/env python3
"""
Real Fault Injection & Concurrency Correctness Verification Suite.
Executes against the live 3-replica Docker Compose stack (Nginx + app-1..3 + MySQL 8.4 + Redis 7.4 + RabbitMQ 3.13).
Verifies EVERY invariant in Sections V and VI without mocking or relaxing checks.
"""
import concurrent.futures
import hashlib
import hmac
import json
import os
import subprocess
import sys
import time
import urllib.error
import urllib.request
import uuid

BASE_URL = os.environ.get("BASE_URL", "http://127.0.0.1:8080")
LOCAL_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def load_env(path=".env"):
    env = {}
    with open(path, "r", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            k, v = line.split("=", 1)
            env[k.strip()] = v.strip()
    return env


def http_req(method, path, body=None, headers=None, timeout=10):
    url = f"{BASE_URL}{path}"
    data = None
    hdrs = dict(headers or {})
    if body is not None:
        if isinstance(body, str):
            data = body.encode("utf-8")
        else:
            data = json.dumps(body, separators=(",", ":")).encode("utf-8")
        hdrs.setdefault("Content-Type", "application/json")
    req = urllib.request.Request(url, data=data, headers=hdrs, method=method)
    try:
        with LOCAL_OPENER.open(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8", errors="replace")
            return resp.status, json.loads(raw) if raw.startswith("{") else raw, dict(resp.headers)
    except urllib.error.HTTPError as he:
        raw = he.read().decode("utf-8", errors="replace")
        try:
            parsed = json.loads(raw)
        except Exception:
            parsed = raw
        return he.code, parsed, dict(he.headers)
    except Exception as ex:
        return 0, {"error": str(ex)}, {}


def mysql_query(env, sql):
    cmd = [
        "docker", "exec", "-e", f"MYSQL_PWD={env['MYSQL_ROOT_PASSWORD']}",
        "ticketing-mysql", "mysql", "-uroot", "-N", "-B", env.get("MYSQL_DB", "scenic_ticketing"),
        "-e", sql
    ]
    return subprocess.check_output(cmd, text=True).strip()


def redis_cmd(env, *args):
    cmd = [
        "docker", "exec", "-e", f"REDISCLI_AUTH={env['REDIS_PASSWORD']}",
        "ticketing-redis", "redis-cli", *args
    ]
    return subprocess.check_output(cmd, text=True).strip()


def sign_cb(secret, ts, nonce, raw_body):
    canonical = f"{ts}.{nonce}.{raw_body}".encode("utf-8")
    return hmac.new(secret.encode("utf-8"), canonical, hashlib.sha256).hexdigest()


def wait_mq_drain(env, max_wait=30):
    t0 = time.time()
    while time.time() - t0 < max_wait:
        try:
            out = subprocess.check_output(
                ["docker", "exec", "ticketing-rabbitmq", "rabbitmqctl", "list_queues", "-q", "name", "messages_ready", "messages_unacknowledged"],
                text=True
            )
            pending = 0
            for line in out.splitlines():
                parts = line.split()
                if len(parts) >= 3 and parts[0] == "ticket.order.create.queue":
                    pending = int(parts[1]) + int(parts[2])
            if pending == 0:
                time.sleep(0.5)
                return True
        except Exception:
            pass
        time.sleep(0.5)
    return False


def wait_order_status(token, order_no, target_statuses, timeout=15):
    t0 = time.time()
    while time.time() - t0 < timeout:
        code, body, _ = http_req("GET", f"/api/v1/orders/{order_no}", headers={"Authorization": f"Bearer {token}"})
        if code == 200 and isinstance(body, dict):
            st = body.get("data", {}).get("status")
            if st in target_statuses:
                return body["data"]
        time.sleep(0.15)
    return None


def create_test_session(admin_token, stock, slot_suffix):
    import datetime
    visit_date = (datetime.date.today() + datetime.timedelta(days=15)).isoformat()
    code, body, _ = http_req("POST", "/api/v1/admin/sessions", body={
        "spotId": 1,
        "ticketTypeId": 1,
        "visitDate": visit_date,
        "slotCode": f"FLT_{slot_suffix}",
        "startTime": "09:00:00",
        "endTime": "12:00:00",
        "basePriceCents": 6000,
        "totalStock": stock,
    }, headers={"Authorization": f"Bearer {admin_token}"})
    assert code == 201, f"Failed creating session: {code} {body}"
    return body["data"]["id"]


def check_session_invariants(env, session_id):
    row = mysql_query(env, f"""
        SELECT total_stock, available_stock, reserved_stock, sold_stock
        FROM ticket_sessions WHERE id = {session_id};
    """)
    total, avail, resv, sold = map(int, row.split("\t"))
    pending_orders = int(mysql_query(env, f"SELECT COALESCE(SUM(quantity),0) FROM ticket_orders WHERE session_id={session_id} AND status='PENDING_PAYMENT';"))
    sold_orders = int(mysql_query(env, f"SELECT COALESCE(SUM(quantity),0) FROM ticket_orders WHERE session_id={session_id} AND status IN ('PAID','REFUND_PENDING');"))
    dup_idem = int(mysql_query(env, f"SELECT COUNT(*) FROM (SELECT user_id, idempotency_key, COUNT(*) c FROM ticket_orders WHERE session_id={session_id} GROUP BY user_id, idempotency_key HAVING c > 1) t;"))
    assert total == avail + resv + sold, f"Conservation broken on session {session_id}: {total} != {avail}+{resv}+{sold}"
    assert avail >= 0 and resv >= 0 and sold >= 0, f"Negative stock on session {session_id}"
    assert resv == pending_orders, f"Reserved mismatch on session {session_id}: session={resv} orders={pending_orders}"
    assert sold == sold_orders, f"Sold mismatch on session {session_id}: session={sold} orders={sold_orders}"
    assert dup_idem == 0, f"Duplicate idempotency orders found: {dup_idem}"
    return {"total": total, "available": avail, "reserved": resv, "sold": sold, "pendingOrders": pending_orders, "soldOrders": sold_orders}


def main():
    env = load_env(".env")
    with open("perf/k6/tokens.json", "r", encoding="utf-8") as f:
        tok_data = json.load(f)
    admin_token = tok_data["adminToken"]
    webhook_secret = tok_data["webhookSecret"]
    users = tok_data["users"]

    results = []

    def record(name, passed, details):
        results.append({"test": name, "passed": passed, "details": details})
        status_str = "PASS" if passed else "FAIL"
        print(f"[FAULT-TEST][{status_str}] {name}: {json.dumps(details, ensure_ascii=False)}", flush=True)

    # =========================================================================
    # 1. HIGH-CONCURRENCY HOT-STOCK CONTENTION + DUPLICATE RETRY IDEMPOTENCY
    # =========================================================================
    sid1 = create_test_session(admin_token, 100, f"HOT_{uuid.uuid4().hex[:6]}")
    tag1 = uuid.uuid4().hex[:8]
    # 350 unique rush requests + 50 duplicate idempotency retries racing for 100 tickets
    tasks = []
    for i in range(350):
        u = users[i % len(users)]
        tasks.append((u["token"], f"hot-{tag1}-{i}"))
    for i in range(50):
        u = users[i % len(users)]
        tasks.append((u["token"], f"hot-{tag1}-{i}"))  # exact duplicate Idempotency-Key!

    def fire_rush(arg):
        tok, idem = arg
        code, body, _ = http_req("POST", "/api/v1/orders/rush",
                                 body={"sessionId": sid1, "quantity": 1, "visitorName": "Contend"},
                                 headers={"Authorization": f"Bearer {tok}", "Idempotency-Key": idem})
        return code, (body.get("data", {}).get("orderNo") if isinstance(body, dict) else None)

    with concurrent.futures.ThreadPoolExecutor(max_workers=80) as ex:
        outcomes = list(ex.map(fire_rush, tasks))
    wait_mq_drain(env, 30)
    inv1 = check_session_invariants(env, sid1)
    accepted_202 = sum(1 for c, _ in outcomes if c == 202)
    idem_200 = sum(1 for c, _ in outcomes if c == 200)
    sold_out_409 = sum(1 for c, _ in outcomes if c == 409)
    errors_other = sum(1 for c, _ in outcomes if c not in (200, 202, 409))
    passed1 = (inv1["available"] == 0 and inv1["reserved"] == 100 and inv1["pendingOrders"] == 100 and errors_other == 0)
    record("01_hot_stock_400_threads_on_100_tickets_and_duplicate_idem", passed1, {
        "sessionId": sid1, "accepted202": accepted_202, "idempotent200": idem_200,
        "soldOut409": sold_out_409, "otherErrors": errors_other, "invariants": inv1
    })

    # =========================================================================
    # 2. CONCURRENT CONFLICTING OPERATIONS ON SAME ORDER (PAY vs CANCEL vs REFUND vs DUP CB)
    # =========================================================================
    sid2 = create_test_session(admin_token, 50, f"RACE_{uuid.uuid4().hex[:6]}")
    race_orders = []
    for i in range(20):
        u = users[400 + i]
        c, b, _ = http_req("POST", "/api/v1/orders/rush",
                           body={"sessionId": sid2, "quantity": 1, "visitorName": f"Race{i}"},
                           headers={"Authorization": f"Bearer {u['token']}", "Idempotency-Key": f"race-{sid2}-{i}"})
        assert c == 202
        ono = b["data"]["orderNo"]
        order_view = wait_order_status(u["token"], ono, {"PENDING_PAYMENT"})
        assert order_view is not None
        # Initiate payment first
        pc, pb, _ = http_req("POST", "/api/v1/payments",
                             body={"orderNo": ono, "channel": "MOCK_ALIPAY"},
                             headers={"Authorization": f"Bearer {u['token']}", "Idempotency-Key": f"pay-race-{sid2}-{i}"})
        assert pc == 201
        race_orders.append((u["token"], ono, pb["data"]["paymentNo"], order_view["totalAmountCents"]))

    def hammer_order(item):
        tok, ono, pno, amt = item
        trade_no = f"GW_RACE_{ono}"
        raw_cb = json.dumps({"paymentNo": pno, "orderNo": ono, "providerTradeNo": trade_no, "amountCents": amt, "result": "SUCCESS"}, separators=(",", ":"))
        ts = str(int(time.time()))

        def op_pay(idx):
            n = f"nrace-{ono}-{idx}-{uuid.uuid4().hex[:6]}"
            return http_req("POST", "/api/v1/payments/callback", body=raw_cb, headers={
                "X-Pay-Timestamp": ts, "X-Pay-Nonce": n, "X-Pay-Signature": sign_cb(webhook_secret, ts, n, raw_cb)
            })[0]

        def op_cancel():
            return http_req("POST", f"/api/v1/orders/{ono}/cancel", headers={"Authorization": f"Bearer {tok}"})[0]

        def op_refund():
            return http_req("POST", f"/api/v1/orders/{ono}/refund", body={"reason": "race"},
                            headers={"Authorization": f"Bearer {tok}", "Idempotency-Key": f"rfd-race-{ono}"})[0]

        with concurrent.futures.ThreadPoolExecutor(max_workers=5) as pool:
            futs = [pool.submit(op_pay, 1), pool.submit(op_pay, 2), pool.submit(op_cancel), pool.submit(op_refund), pool.submit(op_refund)]
            return [f.result() for f in futs]

    for item in race_orders:
        hammer_order(item)

    inv2 = check_session_invariants(env, sid2)
    illegal_states = int(mysql_query(env, f"""
        SELECT COUNT(*) FROM ticket_orders o
        WHERE o.session_id = {sid2}
          AND (
            (o.status = 'PAID' AND o.paid_amount_cents <> o.total_amount_cents)
            OR (o.status = 'CANCELLED' AND o.paid_amount_cents > 0)
            OR (o.status = 'REFUNDED' AND o.refunded_amount_cents <> o.paid_amount_cents)
          );
    """))
    dup_refunds = int(mysql_query(env, f"""
        SELECT COUNT(*) FROM (
            SELECT order_no, COUNT(*) c FROM refund_records
            WHERE order_no IN (SELECT order_no FROM ticket_orders WHERE session_id={sid2})
            GROUP BY order_no HAVING c > 1
        ) t;
    """))
    passed2 = (illegal_states == 0 and dup_refunds == 0)
    record("02_concurrent_pay_cancel_refund_dup_cb_race_on_20_orders", passed2, {
        "sessionId": sid2, "illegalStates": illegal_states, "duplicateRefunds": dup_refunds, "invariants": inv2
    })

    # =========================================================================
    # 3. TIMEOUT CLOSE + DELAYED / OUT-OF-ORDER PAYMENT CALLBACK
    # =========================================================================
    sid3 = create_test_session(admin_token, 20, f"EXP_{uuid.uuid4().hex[:6]}")
    u3 = users[500]
    c3, b3, _ = http_req("POST", "/api/v1/orders/rush",
                         body={"sessionId": sid3, "quantity": 2, "visitorName": "ExpireUser", "customExpireSeconds": 5},
                         headers={"Authorization": f"Bearer {u3['token']}", "Idempotency-Key": f"exp-{sid3}"})
    assert c3 == 202
    ono3 = b3["data"]["orderNo"]
    ov3 = wait_order_status(u3["token"], ono3, {"PENDING_PAYMENT"})
    assert ov3 is not None
    # Wait for RabbitMQ TTL/DLX or DB fallback sweeper to close expired order
    expired_view = wait_order_status(u3["token"], ono3, {"EXPIRED"}, timeout=15)
    assert expired_view is not None, "Order did not expire within 15s"
    # Send delayed payment callback AFTER expiration
    raw_late = json.dumps({"paymentNo": f"PAY_LATE_{ono3}", "orderNo": ono3, "providerTradeNo": f"GW_LATE_{ono3}",
                           "amountCents": ov3["totalAmountCents"], "result": "SUCCESS"}, separators=(",", ":"))
    ts3 = str(int(time.time()))
    n3 = f"nlate-{uuid.uuid4().hex[:8]}"
    lcode, lbody, _ = http_req("POST", "/api/v1/payments/callback", body=raw_late, headers={
        "X-Pay-Timestamp": ts3, "X-Pay-Nonce": n3, "X-Pay-Signature": sign_cb(webhook_secret, ts3, n3, raw_late)
    })
    inv3 = check_session_invariants(env, sid3)
    passed3 = (
        lcode == 200
        and lbody["data"]["orderStatus"] == "EXPIRED"
        and lbody["data"]["paymentStatus"] == "LATE_REFUND_REQUIRED"
        and lbody["data"]["lateRefundTriggered"] is True
        and inv3["available"] == 20 and inv3["reserved"] == 0 and inv3["sold"] == 0
    )
    record("03_order_timeout_close_and_delayed_out_of_order_callback", passed3, {
        "orderNo": ono3, "callbackAck": lbody.get("data"), "invariants": inv3
    })

    # =========================================================================
    # 4. APPLICATION INSTANCE HARD KILL (docker kill -s KILL ticketing-app-2) UNDER TRAFFIC
    # =========================================================================
    sid4 = create_test_session(admin_token, 200, f"KILL_{uuid.uuid4().hex[:6]}")
    kill_results = []
    stop_flag = [False]

    def steady_sender():
        idx = 0
        while not stop_flag[0]:
            u = users[600 + (idx % 200)]
            code, body, hdrs = http_req("POST", "/api/v1/orders/rush",
                                        body={"sessionId": sid4, "quantity": 1, "visitorName": f"Kill{idx}"},
                                        headers={"Authorization": f"Bearer {u['token']}", "Idempotency-Key": f"kill-{sid4}-{idx}"},
                                        timeout=5)
            kill_results.append((code, hdrs.get("X-App-Instance", ""), body.get("data", {}).get("orderNo") if isinstance(body, dict) else None))
            idx += 1
            time.sleep(0.03)

    t_sender = concurrent.futures.ThreadPoolExecutor(max_workers=1)
    fut_sender = t_sender.submit(steady_sender)
    time.sleep(1.5)
    subprocess.run(["docker", "kill", "-s", "KILL", "ticketing-app-2"], check=True, capture_output=True)
    time.sleep(3.5)
    stop_flag[0] = True
    fut_sender.result()
    t_sender.shutdown()

    # Bring app-2 back and wait for drain
    subprocess.run(["docker", "start", "ticketing-app-2"], check=True, capture_output=True)
    wait_mq_drain(env, 30)
    inv4 = check_session_invariants(env, sid4)
    accepted_order_nos = [ono for c, _, ono in kill_results if c == 202 and ono]
    persisted_cnt = int(mysql_query(env, f"SELECT COUNT(*) FROM ticket_orders WHERE session_id={sid4} AND status='PENDING_PAYMENT';"))
    instances_seen = sorted({inst for _, inst, _ in kill_results if inst})
    passed4 = (persisted_cnt == len(accepted_order_nos) and inv4["reserved"] == persisted_cnt and len(accepted_order_nos) > 20)
    record("04_app_instance_hard_kill_and_failover", passed4, {
        "sessionId": sid4, "totalRequests": len(kill_results), "accepted202": len(accepted_order_nos),
        "persistedInDb": persisted_cnt, "instancesServed": instances_seen, "invariants": inv4
    })

    # Wait for app-2 health before next test
    for _ in range(30):
        st = subprocess.check_output(["docker", "inspect", "-f", "{{.State.Health.Status}}", "ticketing-app-2"], text=True).strip()
        if st == "healthy":
            break
        time.sleep(1)

    # =========================================================================
    # 5. REDIS RESTART + CACHE CORRUPTION / ORPHAN RESERVATION + AUTO-RECONCILIATION
    # =========================================================================
    sid5 = create_test_session(admin_token, 50, f"REDIS_{uuid.uuid4().hex[:6]}")
    sid5_drift = create_test_session(admin_token, 60, f"DRIFT_{uuid.uuid4().hex[:6]}")
    # Inject distinct artificial cache drift on sid5_drift AND expired orphan reservation on sid5
    redis_cmd(env, "SET", f"stock:session:{sid5_drift}", "9999")
    redis_cmd(env, "SET", f"stock:session:{sid5}", "47")
    old_ts = str(int((time.time() - 120) * 1000))
    redis_cmd(env, "ZADD", f"resv:session_zset:{sid5}", old_ts, "RSV_ORPHAN_FAKE_001:3")

    rc, rb, _ = http_req("POST", "/api/v1/admin/reconciliation/run?autoRepair=true",
                         headers={"Authorization": f"Bearer {admin_token}"})
    repaired_stock = int(redis_cmd(env, "GET", f"stock:session:{sid5}"))
    repaired_drift_stock = int(redis_cmd(env, "GET", f"stock:session:{sid5_drift}"))
    orphan_left = int(redis_cmd(env, "ZCARD", f"resv:session_zset:{sid5}"))
    issue_types = [iss["issueType"] for iss in rb.get("data", {}).get("issues", [])]

    # Now restart Redis completely and verify graceful recovery + zero oversell even after FLUSHALL!
    redis_cmd(env, "FLUSHALL")
    subprocess.run(["docker", "restart", "ticketing-redis"], check=True, capture_output=True)
    for _ in range(20):
        st = subprocess.check_output(["docker", "inspect", "-f", "{{.State.Health.Status}}", "ticketing-redis"], text=True).strip()
        if st == "healthy":
            break
        time.sleep(0.5)
    # Re-warm automatically on rush request after Redis flush/restart
    u5 = users[700]
    c5, b5, _ = http_req("POST", "/api/v1/orders/rush",
                         body={"sessionId": sid5, "quantity": 2, "visitorName": "PostRedisRestart"},
                         headers={"Authorization": f"Bearer {u5['token']}", "Idempotency-Key": f"post-redis-{sid5}"})
    wait_mq_drain(env, 20)
    inv5 = check_session_invariants(env, sid5)
    post_redis_stock = int(redis_cmd(env, "GET", f"stock:session:{sid5}"))
    passed5 = (
        rc == 200
        and "REDIS_MYSQL_STOCK_DRIFT" in issue_types
        and "ORPHAN_REDIS_RESERVATION" in issue_types
        and repaired_stock == 50
        and repaired_drift_stock == 60
        and orphan_left == 0
        and c5 == 202
        and inv5["available"] == 48 and post_redis_stock == 48
    )
    record("05_redis_restart_flush_and_reconciliation_auto_repair", passed5, {
        "sessionId": sid5, "driftSessionId": sid5_drift, "detectedIssues": issue_types,
        "repairedStock": repaired_stock, "repairedDriftStock": repaired_drift_stock,
        "orphanLeft": orphan_left, "postFlushRushCode": c5, "postFlushRedisStock": post_redis_stock, "invariants": inv5
    })

    # =========================================================================
    # 6. RABBITMQ RESTART (503 + ZERO LEAKED REDIS STOCK) + DUPLICATE MESSAGE REDELIVERY
    # =========================================================================
    sid6 = create_test_session(admin_token, 30, f"MQ_{uuid.uuid4().hex[:6]}")
    u6a = users[710]
    # Create 1 valid order first
    c6_ok, b6_ok, _ = http_req("POST", "/api/v1/orders/rush",
                               body={"sessionId": sid6, "quantity": 2, "visitorName": "MqUser"},
                               headers={"Authorization": f"Bearer {u6a['token']}", "Idempotency-Key": f"mq-ok-{sid6}"})
    assert c6_ok == 202
    ono6 = b6_ok["data"]["orderNo"]
    rsv6 = b6_ok["data"]["reservationToken"]
    ov6 = wait_order_status(u6a["token"], ono6, {"PENDING_PAYMENT"})
    assert ov6 is not None

    # Inject duplicate RabbitMQ message directly into ticket.order.create.queue (simulates redelivery / crash-before-ack)
    dup_msg = json.dumps({
        "orderNo": ono6,
        "reservationToken": rsv6,
        "userId": u6a["id"],
        "spotId": 1,
        "ticketTypeId": 1,
        "sessionId": sid6,
        "quantity": 2,
        "unitPriceCents": 6000,
        "idempotencyKey": f"mq-ok-{sid6}",
        "visitorName": "MqUser",
        "visitorIdEncrypted": None,
        "visitorIdMasked": None,
        "expireSeconds": 900,
        "createdAt": "2026-12-08T02:00:00Z"
    })
    pub_payload = json.dumps({
        "properties": {"content_type": "application/json", "delivery_mode": 2, "headers": {"__TypeId__": "com.scenic.ticketing.order.OrderDtos$OrderCreateMessage"}},
        "routing_key": "order.create",
        "payload": dup_msg,
        "payload_encoding": "string"
    })
    import base64
    rmq_auth = base64.b64encode(f"{env.get('RABBITMQ_USER','ticketing')}:{env['RABBITMQ_PASSWORD']}".encode()).decode()
    rmq_req = urllib.request.Request(
        "http://127.0.0.1:15672/api/exchanges/%2F/ticket.order.exchange/publish",
        data=pub_payload.encode("utf-8"),
        headers={"Content-Type": "application/json", "Authorization": f"Basic {rmq_auth}"},
        method="POST"
    )
    with LOCAL_OPENER.open(rmq_req, timeout=5) as resp:
        assert resp.status == 200
    wait_mq_drain(env, 15)
    inv6_dup = check_session_invariants(env, sid6)

    # Now stop RabbitMQ briefly and send a rush order -> must return 503 AND roll back Redis stock to 28!
    subprocess.run(["docker", "stop", "ticketing-rabbitmq"], check=True, capture_output=True)
    try:
        time.sleep(1.5)
        u6b = users[711]
        c6_down, _, _ = http_req("POST", "/api/v1/orders/rush",
                                 body={"sessionId": sid6, "quantity": 3, "visitorName": "MqDownUser"},
                                 headers={"Authorization": f"Bearer {u6b['token']}", "Idempotency-Key": f"mq-down-{sid6}"},
                                 timeout=8)
        raw_stock = redis_cmd(env, "GET", f"stock:session:{sid6}")
        redis_after_rollback = int(raw_stock) if raw_stock.isdigit() else -1
    finally:
        subprocess.run(["docker", "start", "ticketing-rabbitmq"], check=True, capture_output=True)
    for _ in range(30):
        st = subprocess.check_output(["docker", "inspect", "-f", "{{.State.Health.Status}}", "ticketing-rabbitmq"], text=True).strip()
        if st == "healthy":
            chk = subprocess.run(["docker", "exec", "ticketing-rabbitmq", "rabbitmq-diagnostics", "-q", "check_port_connectivity"], capture_output=True)
            if chk.returncode == 0:
                break
        time.sleep(1)
    time.sleep(8)  # Allow AMQP listeners and publisher channels to reconnect cleanly across all 3 replicas

    # Verify normal operation resumes after RabbitMQ restart
    u6c = users[712]
    c6_recover, _, _ = http_req("POST", "/api/v1/orders/rush",
                                body={"sessionId": sid6, "quantity": 1, "visitorName": "MqRecovered"},
                                headers={"Authorization": f"Bearer {u6c['token']}", "Idempotency-Key": f"mq-rec-{sid6}"})
    wait_mq_drain(env, 20)
    inv6_final = check_session_invariants(env, sid6)
    passed6 = (
        inv6_dup["reserved"] == 2
        and c6_down == 503
        and redis_after_rollback == 28
        and c6_recover == 202
        and inv6_final["reserved"] == 3 and inv6_final["available"] == 27
    )
    record("06_rabbitmq_duplicate_redelivery_and_broker_restart_rollback", passed6, {
        "sessionId": sid6, "afterDupRedelivery": inv6_dup, "codeWhileMqDown": c6_down,
        "redisStockAfterRollback": redis_after_rollback, "codeAfterMqRestart": c6_recover, "finalInvariants": inv6_final
    })

    # =========================================================================
    # 7. MYSQL BRIEF UNAVAILABILITY (docker pause 4s) -> QUEUE RETRY & ZERO LOST ORDERS
    # =========================================================================
    sid7 = create_test_session(admin_token, 40, f"MYSQL_{uuid.uuid4().hex[:6]}")
    # Warm L1 caches across all 3 replicas + Redis stock before pausing MySQL
    for _ in range(9):
        http_req("GET", f"/api/v1/sessions/{sid7}", headers={"Authorization": f"Bearer {users[720]['token']}"})
    redis_cmd(env, "SET", f"stock:session:{sid7}", "40")

    subprocess.run(["docker", "pause", "ticketing-mysql"], check=True, capture_output=True)
    try:
        # While MySQL is paused, rush orders accepted via Redis+RabbitMQ queue cleanly; direct DB read rejects/times out safely
        paused_accepted = []
        for i in range(5):
            u = users[730 + i]
            c, b, _ = http_req("POST", "/api/v1/orders/rush",
                               body={"sessionId": sid7, "quantity": 1, "visitorName": f"DbPause{i}"},
                               headers={"Authorization": f"Bearer {u['token']}", "Idempotency-Key": f"dbp-{sid7}-{i}"},
                               timeout=6)
            if c == 202:
                paused_accepted.append(b["data"]["orderNo"])
        db_read_code, _, _ = http_req("GET", "/api/v1/orders?page=0&size=5",
                                      headers={"Authorization": f"Bearer {users[730]['token']}"}, timeout=6)
        time.sleep(2)
    finally:
        subprocess.run(["docker", "unpause", "ticketing-mysql"], check=True, capture_output=True)
    time.sleep(2)
    wait_mq_drain(env, 30)
    inv7 = check_session_invariants(env, sid7)
    # Every order accepted during MySQL pause MUST be persisted in MySQL with zero loss!
    all_accepted_persisted = True
    for ono in paused_accepted:
        cnt = int(mysql_query(env, f"SELECT COUNT(*) FROM ticket_orders WHERE order_no='{ono}' AND status='PENDING_PAYMENT';"))
        if cnt != 1:
            all_accepted_persisted = False
    passed7 = (len(paused_accepted) >= 1 and all_accepted_persisted and inv7["reserved"] == inv7["pendingOrders"] and db_read_code in (0, 503, 504))
    record("07_mysql_brief_pause_consumer_retry_zero_lost_orders", passed7, {
        "sessionId": sid7, "acceptedDuringMysqlPause": len(paused_accepted),
        "allAcceptedPersisted": all_accepted_persisted,
        "dbReadCodeWhilePaused": db_read_code, "invariantsAfterUnpause": inv7
    })

    # =========================================================================
    # 7b. NETWORK LATENCY / CLIENT TIMEOUT + RETRY WITH SAME IDEMPOTENCY KEY
    # =========================================================================
    sid_to = create_test_session(admin_token, 20, f"TMO_{uuid.uuid4().hex[:6]}")
    u_to = users[750]
    idem_to = f"timeout-retry-{sid_to}"
    # Attempt 1: ultra-short socket timeout (simulating network drop/latency after request dispatch)
    c_to1, _, _ = http_req("POST", "/api/v1/orders/rush",
                           body={"sessionId": sid_to, "quantity": 2, "visitorName": "TimeoutRetry"},
                           headers={"Authorization": f"Bearer {u_to['token']}", "Idempotency-Key": idem_to},
                           timeout=0.002)
    time.sleep(0.3)
    # Attempt 2 & 3: client retries safely with identical Idempotency-Key
    c_to2, b_to2, _ = http_req("POST", "/api/v1/orders/rush",
                               body={"sessionId": sid_to, "quantity": 2, "visitorName": "TimeoutRetry"},
                               headers={"Authorization": f"Bearer {u_to['token']}", "Idempotency-Key": idem_to},
                               timeout=5)
    c_to3, b_to3, _ = http_req("POST", "/api/v1/orders/rush",
                               body={"sessionId": sid_to, "quantity": 2, "visitorName": "TimeoutRetry"},
                               headers={"Authorization": f"Bearer {u_to['token']}", "Idempotency-Key": idem_to},
                               timeout=5)
    wait_mq_drain(env, 15)
    inv_to = check_session_invariants(env, sid_to)
    cnt_to_orders = int(mysql_query(env, f"SELECT COUNT(*) FROM ticket_orders WHERE session_id={sid_to};"))
    passed_to = (
        c_to2 in (200, 202) and c_to3 in (200, 202)
        and b_to2["data"]["orderNo"] == b_to3["data"]["orderNo"]
        and cnt_to_orders == 1
        and inv_to["reserved"] == 2 and inv_to["available"] == 18
    )
    record("07b_network_timeout_and_idempotent_retry", passed_to, {
        "sessionId": sid_to, "attempt1Code": c_to1, "attempt2Code": c_to2, "attempt3Code": c_to3,
        "orderNo": b_to2.get("data", {}).get("orderNo"), "dbOrderCount": cnt_to_orders, "invariants": inv_to
    })

    # =========================================================================
    # 8. ONLINE BACKUP & VERIFIED RESTORE INTO ISOLATED VERIFICATION DB
    # =========================================================================
    bkp_out = subprocess.check_output(["bash", "ops/backup/backup.sh"], text=True)
    bkp_file = None
    for line in bkp_out.splitlines():
        if "Completed:" in line:
            bkp_file = line.split("Completed:")[1].strip().split(" ")[0]
    assert bkp_file and os.path.exists(bkp_file), f"Backup file missing: {bkp_out}"
    rst_out = subprocess.check_output(["bash", "ops/backup/restore.sh", bkp_file, "scenic_ticketing_restore_verify"], text=True)
    # Cleanup temporary verification DB after checking row counts
    orig_orders = int(mysql_query(env, "SELECT COUNT(*) FROM ticket_orders;"))
    restored_orders = int(subprocess.check_output([
        "docker", "exec", "-e", f"MYSQL_PWD={env['MYSQL_ROOT_PASSWORD']}",
        "ticketing-mysql", "mysql", "-uroot", "-N", "-B", "scenic_ticketing_restore_verify",
        "-e", "SELECT COUNT(*) FROM ticket_orders;"
    ], text=True).strip())
    subprocess.run([
        "docker", "exec", "-e", f"MYSQL_PWD={env['MYSQL_ROOT_PASSWORD']}",
        "ticketing-mysql", "mysql", "-uroot", "-e", "DROP DATABASE IF EXISTS scenic_ticketing_restore_verify;"
    ], check=True)
    passed8 = (restored_orders > 0 and abs(orig_orders - restored_orders) <= 50 and "stock_conservation_violations\n0" in rst_out.replace("\r", ""))
    record("08_mysql_online_backup_checksum_and_restore_verification", passed8, {
        "backupFile": bkp_file, "origOrders": orig_orders, "restoredOrders": restored_orders
    })

    # =========================================================================
    # FINAL RECONCILIATION SWEEP
    # =========================================================================
    frc, frb, _ = http_req("POST", "/api/v1/admin/reconciliation/run?autoRepair=true",
                           headers={"Authorization": f"Bearer {admin_token}"})
    final_recon = frb.get("data", {})
    unresolved = final_recon.get("issuesFound", 0) - final_recon.get("issuesRepaired", 0)
    passed_recon = (frc == 200 and unresolved == 0)
    record("09_post_fault_full_reconciliation_clean", passed_recon, {
        "runNo": final_recon.get("runNo"), "status": final_recon.get("status"),
        "sessionsChecked": final_recon.get("sessionsChecked"),
        "issuesFound": final_recon.get("issuesFound"), "issuesRepaired": final_recon.get("issuesRepaired")
    })

    os.makedirs("perf/results", exist_ok=True)
    with open("perf/results/fault_injection_results.json", "w", encoding="utf-8") as f:
        json.dump(results, f, indent=2, ensure_ascii=False)

    all_passed = all(r["passed"] for r in results)
    print(f"\n[FAULT-TEST] SUMMARY: {sum(1 for r in results if r['passed'])}/{len(results)} passed -> {'ALL PASSED' if all_passed else 'FAILURES PRESENT'}")
    sys.exit(0 if all_passed else 1)


if __name__ == "__main__":
    main()
