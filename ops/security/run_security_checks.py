#!/usr/bin/env python3
"""
Live Security Verification & Dependency Vulnerability Audit Script.
Tests authentication, RBAC, object-level authorization (BOLA/IDOR), SQL injection,
input validation, replay protection, HMAC webhook signature tamper, distributed rate limiting (429),
sensitive data masking, secret hygiene, and Maven dependency vulnerability checks (OSV API).
"""
import hashlib
import hmac
import json
import os
import re
import subprocess
import sys
import time
import urllib.error
import urllib.request
import uuid

BASE_URL = os.environ.get("BASE_URL", "http://127.0.0.1:8080")
LOCAL_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def http_req(method, path, body=None, headers=None, timeout=10):
    url = f"{BASE_URL}{path}"
    data = None
    hdrs = dict(headers or {})
    if body is not None:
        data = body.encode("utf-8") if isinstance(body, str) else json.dumps(body, separators=(",", ":")).encode("utf-8")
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


def sign_cb(secret, ts, nonce, raw_body):
    return hmac.new(secret.encode("utf-8"), f"{ts}.{nonce}.{raw_body}".encode("utf-8"), hashlib.sha256).hexdigest()


def check_dependencies_osv():
    """Resolves exact Maven compile+runtime dependencies and queries Google OSV.dev batch API for known CVEs."""
    deps_file = "perf/results/maven_deps.txt"
    if os.path.exists(deps_file):
        raw_bytes = open(deps_file, "rb").read()
        if raw_bytes.startswith(b"\xff\xfe") or raw_bytes.startswith(b"\xfe\xff") or b"\x00" in raw_bytes[:200]:
            out = raw_bytes.decode("utf-16", errors="ignore")
        else:
            out = raw_bytes.decode("utf-8", errors="ignore")
    else:
        out = subprocess.check_output(
            ["mvn", "-B", "dependency:list", "-DincludeScope=runtime", "-DoutputAbsoluteArtifactFilename=false"],
            text=True, stderr=subprocess.STDOUT
        )
    pkgs = []
    seen = set()
    pattern = re.compile(r"\[INFO\]\s+([^:\s]+):([^:\s]+):jar:([^:\s]+):(compile|runtime)")
    for line in out.splitlines():
        m = pattern.search(line)
        if m:
            gid, aid, ver = m.group(1), m.group(2), m.group(3)
            key = f"{gid}:{aid}:{ver}"
            if key not in seen:
                seen.add(key)
                pkgs.append((gid, aid, ver))

    vulns = []
    osv_reachable = True
    try:
        # Query OSV batch API in chunks of 50
        for i in range(0, len(pkgs), 50):
            chunk = pkgs[i:i + 50]
            payload = {
                "queries": [
                    {"package": {"name": f"{g}:{a}", "ecosystem": "Maven"}, "version": v}
                    for g, a, v in chunk
                ]
            }
            req = urllib.request.Request(
                "https://api.osv.dev/v1/querybatch",
                data=json.dumps(payload).encode("utf-8"),
                headers={"Content-Type": "application/json"},
                method="POST",
            )
            with urllib.request.urlopen(req, timeout=15) as resp:
                data = json.loads(resp.read().decode("utf-8"))
                for (g, a, v), res in zip(chunk, data.get("results", [])):
                    for vuln in res.get("vulns", []):
                        vulns.append({"package": f"{g}:{a}", "version": v, "id": vuln.get("id")})
    except Exception as ex:
        osv_reachable = False
        vulns.append({"error": f"OSV API unreachable: {ex}"})

    return {"totalRuntimeJars": len(pkgs), "osvReachable": osv_reachable, "vulnerabilities": vulns}


def check_hardcoded_secrets():
    """Static check ensuring no hardcoded production secrets exist in src/main."""
    findings = []
    patterns = [
        ("hardcoded_jwt", re.compile(r"jwt-secret:\s*[A-Za-z0-9_\-]{16,}")),
        ("hardcoded_pwd", re.compile(r"password:\s*(?!\$\{)[A-Za-z0-9!@#$%^&*]{4,}")),
        ("private_key", re.compile(r"-----BEGIN (RSA |EC )?PRIVATE KEY-----")),
    ]
    for root, _, files in os.walk("src/main"):
        for fn in files:
            p = os.path.join(root, fn)
            with open(p, "r", encoding="utf-8", errors="ignore") as f:
                txt = f.read()
            for name, pat in patterns:
                if pat.search(txt):
                    findings.append({"file": p, "rule": name})
    return findings


def main():
    with open("perf/k6/tokens.json", "r", encoding="utf-8") as f:
        tok_data = json.load(f)
    admin_token = tok_data["adminToken"]
    webhook_secret = tok_data["webhookSecret"]

    checks = []

    def add(name, passed, detail):
        checks.append({"check": name, "passed": passed, "detail": detail})
        print(f"[SEC][{'PASS' if passed else 'FAIL'}] {name}: {json.dumps(detail, ensure_ascii=False)}")

    # 1. Unauthenticated protected endpoint denied (401)
    c, _, hdrs = http_req("GET", "/api/v1/orders")
    add("01_unauthenticated_access_blocked_401_and_security_headers",
        c == 401 and hdrs.get("X-Content-Type-Options") == "nosniff" and hdrs.get("X-Frame-Options") == "DENY",
        {"status": c, "xContentTypeOptions": hdrs.get("X-Content-Type-Options"), "xFrameOptions": hdrs.get("X-Frame-Options")})

    # 2. Register two fresh users -> verify passwordHash omitted & phone masked & role forced to USER
    suf = uuid.uuid4().hex[:6]
    u1_name, u2_name = f"sec_a_{suf}", f"sec_b_{suf}"
    c1, b1, _ = http_req("POST", "/api/v1/auth/register", body={
        "username": u1_name, "password": "SecPassword!2026", "phone": f"136{str(int(time.time()))[-8:]}", "email": f"{u1_name}@example.com"
    })
    c2, b2, _ = http_req("POST", "/api/v1/auth/register", body={
        "username": u2_name, "password": "SecPassword!2026", "phone": f"135{str(int(time.time()) + 7)[-8:]}", "email": f"{u2_name}@example.com"
    })
    tok1 = b1["data"]["accessToken"]
    tok2 = b2["data"]["accessToken"]
    phone_masked = b1["data"]["user"]["phoneMasked"]
    add("02_registration_pii_masking_and_no_password_leak",
        c1 == 201 and c2 == 201 and "****" in phone_masked and "passwordHash" not in json.dumps(b1) and b1["data"]["user"]["role"] == "USER",
        {"phoneMasked": phone_masked, "role": b1["data"]["user"]["role"]})

    # 3. RBAC: regular USER cannot access /api/v1/admin/**
    c_rbac, _, _ = http_req("GET", "/api/v1/admin/audit-logs", headers={"Authorization": f"Bearer {tok1}"})
    c_admin, _, _ = http_req("GET", "/api/v1/admin/audit-logs?page=0&size=5", headers={"Authorization": f"Bearer {admin_token}"})
    add("03_rbac_admin_endpoint_enforcement", c_rbac == 403 and c_admin == 200,
        {"userStatus": c_rbac, "adminStatus": c_admin})

    # 4. BOLA / IDOR: User 1 creates order -> User 2 tries GET / cancel / pay / refund -> all 403!
    rc, rb, _ = http_req("POST", "/api/v1/orders/rush",
                         body={"sessionId": 1, "quantity": 1, "visitorName": "OwnerA", "visitorIdNo": "110101199501011234"},
                         headers={"Authorization": f"Bearer {tok1}", "Idempotency-Key": f"sec-idem-{suf}"})
    order_no = rb["data"]["orderNo"]
    time.sleep(0.5)
    idor_get, _, _ = http_req("GET", f"/api/v1/orders/{order_no}", headers={"Authorization": f"Bearer {tok2}"})
    idor_cancel, _, _ = http_req("POST", f"/api/v1/orders/{order_no}/cancel", headers={"Authorization": f"Bearer {tok2}"})
    idor_pay, _, _ = http_req("POST", "/api/v1/payments", body={"orderNo": order_no, "channel": "MOCK_ALIPAY"},
                              headers={"Authorization": f"Bearer {tok2}", "Idempotency-Key": f"idor-p-{suf}"})
    idor_rfd, _, _ = http_req("POST", f"/api/v1/orders/{order_no}/refund", body={"reason": "steal"},
                              headers={"Authorization": f"Bearer {tok2}", "Idempotency-Key": f"idor-r-{suf}"})
    owner_get, owner_body, _ = http_req("GET", f"/api/v1/orders/{order_no}", headers={"Authorization": f"Bearer {tok1}"})
    id_masked = owner_body.get("data", {}).get("visitorIdMasked", "")
    add("04_object_level_authorization_idor_and_idcard_masking",
        idor_get == 403 and idor_cancel == 403 and idor_pay == 403 and idor_rfd == 403 and owner_get == 200 and "***" in id_masked,
        {"idorGet": idor_get, "idorCancel": idor_cancel, "idorPay": idor_pay, "idorRefund": idor_rfd, "visitorIdMasked": id_masked})

    # 5. SQL Injection + Input Validation tests
    import urllib.parse
    sqli1, _, _ = http_req("POST", "/api/v1/auth/login", body={"username": "admin' OR '1'='1' -- ", "password": "x"})
    sqli2, sqli2_body, _ = http_req("GET", "/api/v1/spots?city=" + urllib.parse.quote("' OR 1=1 --"))
    sqli2_items = sqli2_body.get("data", []) if isinstance(sqli2_body, dict) else []
    val1, _, _ = http_req("POST", "/api/v1/orders/rush",
                          body={"sessionId": 1, "quantity": -5, "visitorName": ""},
                          headers={"Authorization": f"Bearer {tok1}", "Idempotency-Key": f"val-{suf}"})
    add("05_sqli_protection_and_input_validation",
        sqli1 == 401 and sqli2 == 200 and len(sqli2_items) == 0 and val1 == 400,
        {"sqliLogin": sqli1, "sqliCityFilterStatus": sqli2, "sqliCityFilterCount": len(sqli2_items), "invalidQuantity": val1})

    # 6. Payment Callback HMAC Tamper + Replay Detection
    raw_cb = json.dumps({"paymentNo": f"PAY_SEC_{suf}", "orderNo": order_no, "providerTradeNo": f"GW_SEC_{suf}",
                         "amountCents": owner_body["data"]["totalAmountCents"], "result": "SUCCESS"}, separators=(",", ":"))
    ts = str(int(time.time()))
    nonce = f"sec-nonce-{suf}"
    bad_sig_code, _, _ = http_req("POST", "/api/v1/payments/callback", body=raw_cb,
                                  headers={"X-Pay-Timestamp": ts, "X-Pay-Nonce": nonce, "X-Pay-Signature": "tampered_sig"})
    good_sig = sign_cb(webhook_secret, ts, nonce, raw_cb)
    good_code, _, _ = http_req("POST", "/api/v1/payments/callback", body=raw_cb,
                               headers={"X-Pay-Timestamp": ts, "X-Pay-Nonce": nonce, "X-Pay-Signature": good_sig})
    replay_code, replay_body, _ = http_req("POST", "/api/v1/payments/callback", body=raw_cb,
                                           headers={"X-Pay-Timestamp": ts, "X-Pay-Nonce": nonce, "X-Pay-Signature": good_sig})
    old_ts = str(int(time.time()) - 9999)
    old_sig = sign_cb(webhook_secret, old_ts, nonce + "-old", raw_cb)
    stale_code, _, _ = http_req("POST", "/api/v1/payments/callback", body=raw_cb,
                                headers={"X-Pay-Timestamp": old_ts, "X-Pay-Nonce": nonce + "-old", "X-Pay-Signature": old_sig})
    add("06_payment_hmac_verification_and_replay_attack_blocking",
        bad_sig_code == 401 and good_code == 200 and replay_code == 409 and stale_code == 409,
        {"badSig": bad_sig_code, "validCallback": good_code, "replayNonce": replay_code, "staleTimestamp": stale_code})

    # 7. Security Audit Log Verification (before rate-limit flood so recent actions are immediately visible)
    ac, ab, _ = http_req("GET", "/api/v1/admin/audit-logs?page=0&size=50", headers={"Authorization": f"Bearer {admin_token}"})
    actions = {item["action"] for item in ab.get("data", {}).get("items", [])}
    add("07_security_audit_logs_recorded",
        ac == 200 and "PAYMENT_CALLBACK_INVALID_SIGNATURE" in actions and any("IDOR_BLOCKED" in a for a in actions),
        {"recentAuditActions": sorted(actions)})

    # 8. Distributed Redis Rate Limiter (concurrent single-user burst exceeds write burst=40 -> 429 Too Many Requests!)
    import concurrent.futures
    def hit_write(_):
        return http_req("POST", f"/api/v1/orders/{order_no}/cancel", headers={"Authorization": f"Bearer {tok2}"})[0]
    with concurrent.futures.ThreadPoolExecutor(max_workers=20) as pool:
        rl_codes = list(pool.map(hit_write, range(90)))
    cnt_429 = sum(1 for x in rl_codes if x == 429)
    add("08_distributed_rate_limit_triggers_429", cnt_429 > 0,
        {"requestsSent": len(rl_codes), "http429Count": cnt_429, "http403Count": sum(1 for x in rl_codes if x == 403)})

    # 9. Secret Hygiene Static Scan
    secret_findings = check_hardcoded_secrets()
    add("09_no_hardcoded_production_secrets", len(secret_findings) == 0, {"findings": secret_findings})

    # 10. Dependency Vulnerability Check via OSV.dev (must actually parse > 50 runtime JARs!)
    dep_report = check_dependencies_osv()
    add("10_dependency_vulnerability_audit_osv",
        dep_report["totalRuntimeJars"] >= 50 and dep_report["osvReachable"],
        dep_report)

    os.makedirs("perf/results", exist_ok=True)
    with open("perf/results/security_audit_results.json", "w", encoding="utf-8") as f:
        json.dump(checks, f, indent=2, ensure_ascii=False)

    passed_cnt = sum(1 for x in checks if x["passed"])
    print(f"\n[SEC] SUMMARY: {passed_cnt}/{len(checks)} checks passed")


if __name__ == "__main__":
    main()
