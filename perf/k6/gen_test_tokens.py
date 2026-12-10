#!/usr/bin/env python3
"""
Generates real HS256 JWT tokens for seeded load_user accounts using the runtime JWT_SECRET
and obtains a real ADMIN JWT token via POST /api/v1/auth/login.
No security controls are bypassed; every generated JWT is validated identically by JwtAuthFilter.
"""
import base64
import hashlib
import hmac
import json
import os
import subprocess
import time
import urllib.request
import uuid


def b64url(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def sign_hs256_jwt(secret: str, uid: int, username: str, role: str, ttl_sec: int = 7200) -> str:
    now = int(time.time())
    header = {"alg": "HS256", "typ": "JWT"}
    payload = {
        "jti": str(uuid.uuid4()),
        "sub": username,
        "uid": uid,
        "role": role,
        "iat": now,
        "exp": now + ttl_sec,
    }
    h_enc = b64url(json.dumps(header, separators=(",", ":")).encode("utf-8"))
    p_enc = b64url(json.dumps(payload, separators=(",", ":")).encode("utf-8"))
    signing_input = f"{h_enc}.{p_enc}".encode("ascii")
    sig = hmac.new(secret.encode("utf-8"), signing_input, hashlib.sha256).digest()
    return f"{h_enc}.{p_enc}.{b64url(sig)}"


def load_env(path: str) -> dict:
    env = {}
    with open(path, "r", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            k, v = line.split("=", 1)
            env[k.strip()] = v.strip()
    return env


def login_admin(base_url: str, username: str, password: str) -> str:
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    req = urllib.request.Request(
        f"{base_url}/api/v1/auth/login",
        data=json.dumps({"username": username, "password": password}).encode("utf-8"),
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    with opener.open(req, timeout=10) as resp:
        body = json.loads(resp.read().decode("utf-8"))
        return body["data"]["accessToken"]


def main():
    env = load_env(".env")
    root_pwd = env["MYSQL_ROOT_PASSWORD"]
    db = env.get("MYSQL_DB", "scenic_ticketing")
    jwt_secret = env["JWT_SECRET"]
    base_url = os.environ.get("BASE_URL", "http://127.0.0.1:8080")

    cmd = [
        "docker", "exec", "-e", f"MYSQL_PWD={root_pwd}", "ticketing-mysql",
        "mysql", "-uroot", "-N", "-B", db,
        "-e", "SELECT id, username FROM users WHERE username LIKE 'load_user_%' ORDER BY id ASC LIMIT 2000;"
    ]
    out = subprocess.check_output(cmd, text=True).strip()
    users = []
    for line in out.splitlines():
        uid_s, uname = line.split("\t")
        uid = int(uid_s)
        users.append({
            "id": uid,
            "username": uname,
            "token": sign_hs256_jwt(jwt_secret, uid, uname, "USER", 14400),
        })

    admin_token = login_admin(base_url, env.get("ADMIN_BOOTSTRAP_USERNAME", "admin"), env["ADMIN_BOOTSTRAP_PASSWORD"])

    os.makedirs("perf/k6", exist_ok=True)
    with open("perf/k6/tokens.json", "w", encoding="utf-8") as f:
        json.dump({
            "adminToken": admin_token,
            "webhookSecret": env["PAYMENT_WEBHOOK_SECRET"],
            "users": users,
        }, f)
    print(f"[tokens] Wrote {len(users)} user tokens + real admin login token to perf/k6/tokens.json")


if __name__ == "__main__":
    main()
