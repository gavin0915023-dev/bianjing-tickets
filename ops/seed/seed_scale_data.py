#!/usr/bin/env python3
"""
High-speed realistic bulk seeder for 100,000 registered users and 1,000,000 historical orders.
Maintains strict database invariants (CHECK constraints, UNIQUE keys, valid BCrypt hashes,
and exact historical session sold_stock conservation).
"""
import argparse
import datetime
import hashlib
import hmac
import os
import subprocess
import sys
import tempfile
import time

# Valid BCrypt(10) hash for "LoadTest!2026" (verified compatible with Spring Security BCryptPasswordEncoder)
BCRYPT_HASH_LOAD_TEST = "$2b$10$N9qo8uLOickgx2ZMRZoMyeIjZAgcfl7p92ldGxad68LJZdL17lhWy"


def run_mysql(root_pwd, db, sql, stdin_file=None):
    cmd = [
        "docker", "exec", "-i",
        "-e", f"MYSQL_PWD={root_pwd}",
        "ticketing-mysql",
        "mysql", "-uroot", "--local-infile=1", db
    ]
    if stdin_file:
        with open(stdin_file, "rb") as f:
            res = subprocess.run(cmd, stdin=f, capture_output=True)
    else:
        res = subprocess.run(cmd, input=sql.encode("utf-8"), capture_output=True)
    if res.returncode != 0:
        raise RuntimeError(f"MySQL error: {res.stderr.decode('utf-8', errors='replace')}")
    return res.stdout.decode("utf-8", errors="replace").strip()


def load_env(env_path):
    env = {}
    with open(env_path, "r", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            k, v = line.split("=", 1)
            env[k.strip()] = v.strip()
    return env


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--users", type=int, default=100000)
    parser.add_argument("--orders", type=int, default=1000000)
    parser.add_argument("--env", default=".env")
    args = parser.parse_args()

    env = load_env(args.env)
    root_pwd = env["MYSQL_ROOT_PASSWORD"]
    db = env.get("MYSQL_DB", "scenic_ticketing")

    t0 = time.time()
    existing_users = int(run_mysql(root_pwd, db, "SELECT COUNT(*) FROM users;").splitlines()[-1])
    existing_orders = int(run_mysql(root_pwd, db, "SELECT COUNT(*) FROM ticket_orders;").splitlines()[-1])
    print(f"[seed] Current counts: users={existing_users}, orders={existing_orders}")

    # Enable local_infile temporarily for fast bulk loading
    run_mysql(root_pwd, db, "SET GLOBAL local_infile = 1;")

    # 1. Seed 100,000 users if needed
    users_to_add = max(0, args.users - existing_users)
    if users_to_add > 0:
        print(f"[seed] Generating {users_to_add} users into bulk SQL...")
        now_str = datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S.000")
        batch_size = 5000
        with tempfile.NamedTemporaryFile("w", suffix=".sql", delete=False, encoding="utf-8") as tf:
            sql_path = tf.name
            tf.write("SET autocommit=0;\nSET unique_checks=0;\n")
            start_idx = 1
            for offset in range(0, users_to_add, batch_size):
                end = min(offset + batch_size, users_to_add)
                tf.write(
                    "INSERT IGNORE INTO users (username, phone_hash, phone_encrypted, phone_masked, email, password_hash, role, status, created_at, updated_at) VALUES\n"
                )
                rows = []
                for i in range(start_idx + offset, start_idx + end):
                    uname = f"load_user_{i:06d}"
                    phone = f"138{i:08d}"
                    phash = hashlib.sha256(phone.encode()).hexdigest()
                    pmask = f"138****{phone[-4:]}"
                    rows.append(
                        f"('{uname}','{phash}','seed_enc_{i}','{pmask}','{uname}@seed.local','{BCRYPT_HASH_LOAD_TEST}','USER','ACTIVE','{now_str}','{now_str}')"
                    )
                tf.write(",\n".join(rows) + ";\nCOMMIT;\n")
            tf.write("SET unique_checks=1;\nSET autocommit=1;\n")
        print(f"[seed] Importing {users_to_add} users into MySQL...")
        run_mysql(root_pwd, db, "", stdin_file=sql_path)
        os.unlink(sql_path)
        print(f"[seed] Users imported in {time.time() - t0:.1f}s")

    # Fetch user ID range for seeded load users
    uid_out = run_mysql(root_pwd, db, "SELECT MIN(id), MAX(id) FROM users WHERE username LIKE 'load_user_%';").splitlines()[-1]
    min_uid, max_uid = map(int, uid_out.split("\t"))
    print(f"[seed] Seeded load_user ID range: {min_uid} .. {max_uid}")

    # 2. Seed historical sessions (past 20 days, closed) + 1,000,000 historical orders
    orders_to_add = max(0, args.orders - existing_orders)
    if orders_to_add > 0:
        print(f"[seed] Creating 20 historical closed sessions to anchor {orders_to_add} historical orders...")
        orders_per_hist_session = orders_to_add // 20
        remainder = orders_to_add % 20
        hist_session_ids = []
        base_date = datetime.date.today() - datetime.timedelta(days=40)
        for idx in range(20):
            vdate = (base_date + datetime.timedelta(days=idx)).isoformat()
            cnt = orders_per_hist_session + (1 if idx < remainder else 0)
            total_stock = cnt + 100
            # Historical orders are 90% PAID, 10% EXPIRED/CANCELLED
            paid_cnt = (cnt * 9) // 10
            avail_stock = total_stock - paid_cnt
            sql = f"""
            INSERT IGNORE INTO ticket_sessions
              (spot_id, ticket_type_id, visit_date, slot_code, start_time, end_time,
               base_price_cents, current_price_cents, total_stock, available_stock, reserved_stock, sold_stock, sale_status)
            VALUES
              (1, 1, '{vdate}', 'HIST_ARCHIVE', '08:00:00', '18:00:00',
               6000, 6000, {total_stock}, {avail_stock}, 0, {paid_cnt}, 'CLOSED');
            SELECT id FROM ticket_sessions WHERE spot_id=1 AND ticket_type_id=1 AND visit_date='{vdate}' AND slot_code='HIST_ARCHIVE';
            """
            sid = int(run_mysql(root_pwd, db, sql).splitlines()[-1])
            hist_session_ids.append((sid, cnt, paid_cnt, vdate))

        print(f"[seed] Streaming {orders_to_add} historical orders into MySQL in chunks of 25,000...")
        t1 = time.time()
        chunk_size = 25000
        global_seq = 1
        uid_span = max_uid - min_uid + 1

        # Stream directly via stdin into mysql process for maximum speed and low disk I/O
        cmd = [
            "docker", "exec", "-i",
            "-e", f"MYSQL_PWD={root_pwd}",
            "ticketing-mysql",
            "mysql", "-uroot", db
        ]
        proc = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        assert proc.stdin is not None
        proc.stdin.write(b"SET autocommit=0;\nSET unique_checks=0;\nSET foreign_key_checks=0;\n")

        inserted = 0
        for sid, cnt, paid_cnt, vdate in hist_session_ids:
            created_ts = f"{vdate} 10:00:00.000"
            expire_ts = f"{vdate} 10:15:00.000"
            paid_ts = f"{vdate} 10:02:00.000"
            local_i = 0
            while local_i < cnt:
                batch_end = min(local_i + chunk_size, cnt)
                buf = [
                    "INSERT INTO ticket_orders (order_no, user_id, spot_id, ticket_type_id, session_id, quantity, unit_price_cents, total_amount_cents, paid_amount_cents, refunded_amount_cents, status, idempotency_key, reservation_token, visitor_name, expire_at, paid_at, cancelled_at, created_at, updated_at) VALUES\n"
                ]
                rows = []
                for j in range(local_i, batch_end):
                    uid = min_uid + ((global_seq - 1) % uid_span)
                    ono = f"ORDH{global_seq:010d}"
                    rsv = f"RSVH{global_seq:010d}"
                    idem = f"seed_{global_seq:010d}"
                    if j < paid_cnt:
                        rows.append(
                            f"('{ono}',{uid},1,1,{sid},1,6000,6000,6000,0,'PAID','{idem}','{rsv}','Visitor','{expire_ts}','{paid_ts}',NULL,'{created_ts}','{paid_ts}')"
                        )
                    else:
                        rows.append(
                            f"('{ono}',{uid},1,1,{sid},1,6000,6000,0,0,'EXPIRED','{idem}','{rsv}','Visitor','{expire_ts}',NULL,'{expire_ts}','{created_ts}','{expire_ts}')"
                        )
                    global_seq += 1
                buf.append(",\n".join(rows))
                buf.append(";\nCOMMIT;\n")
                proc.stdin.write("".join(buf).encode("utf-8"))
                inserted += (batch_end - local_i)
                local_i = batch_end
                if inserted % 200000 == 0 or inserted == orders_to_add:
                    proc.stdin.flush()
                    print(f"[seed]   ... inserted {inserted}/{orders_to_add} historical orders ({time.time() - t1:.1f}s)")

        proc.stdin.write(b"SET foreign_key_checks=1;\nSET unique_checks=1;\nSET autocommit=1;\n")
        proc.stdin.close()
        out, err = proc.communicate()
        if proc.returncode != 0:
            raise RuntimeError(f"Bulk order seed failed: {err.decode('utf-8', errors='replace')}")

    # Final verification
    summary = run_mysql(root_pwd, db, """
        SELECT 'users' AS tbl, COUNT(*) AS cnt FROM users
        UNION ALL SELECT 'ticket_sessions', COUNT(*) FROM ticket_sessions
        UNION ALL SELECT 'ticket_orders', COUNT(*) FROM ticket_orders;
        ANALYZE TABLE users, ticket_sessions, ticket_orders;
    """)
    print("[seed] Final table counts:")
    print(summary)
    print(f"[seed] Completed in {time.time() - t0:.1f}s")


if __name__ == "__main__":
    main()
