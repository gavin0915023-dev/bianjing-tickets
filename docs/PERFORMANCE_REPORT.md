# Performance Benchmark & Capacity Analysis Report

## 1. Test Environment & Hardware Baseline (Full Transparency)

All benchmarks were executed against the **real 7-container Docker Compose cluster** (`nginx:1.27` + `3x Java 21 / Spring Boot 3.5.16` + `mysql:8.4` + `redis:7.4` + `rabbitmq:3.13`) with **all security controls enabled** (JWT validation, per-user distributed Redis Lua rate limiting, HMAC-SHA256 webhook verification, BCrypt, MySQL ACID durability `innodb_flush_log_at_trx_commit=1`, `sync_binlog=1`, and **100,000 registered users + 1,000,000+ historical orders** live in MySQL).

- **Host CPU**: AMD Ryzen 7 7840HS (8 physical cores / 16 logical threads)
- **Host RAM**: 15.19 GB physical RAM (WSL2 Linux VM allocated **7.89 GB RAM**, 16 vCPUs)
- **Storage**: Single local NVMe SSD via Windows NTFS -> WSL2 virtual disk (VHDX)
- **Load Generator**: `grafana/k6:latest` running inside `ticketing-net` Docker bridge network (eliminating Windows NAT proxy distortion, though competing for the same 8 physical CPU cores as the SUT)
- **Container Resource Limits**: MySQL `1800M` (`innodb_buffer_pool_size=1G`, `max_connections=500`), Redis `640M` (`512mb maxmemory`, `noeviction`, `AOF everysec`), RabbitMQ `1024M` (`vm_memory_high_watermark=0.7`), 3x App containers `768M` each (`-Xms384m -Xmx640m`, G1GC, HikariCP 40/node, RabbitMQ consumers `2..3/node`, `prefetch=10`), Nginx `128M` (`keepalive 256`, `least_conn`).
- **Raw Data Artifacts**: `perf/results/benchmark_master_report.json`, `perf/results/*_summary.json`, `perf/results/*_telemetry.json`, `perf/results/*_stdout.log`.

## 2. Explicit Separation of Throughput Tiers

As required by Section IV, the system's three throughput tiers are measured and reported separately:

| Throughput Tier | Workload / Endpoint | Measured Sustained Throughput | P50 | P95 | P99 | Unexpected Error Rate | Target Comparison |
|---|---|---:|---:|---:|---:|---:|---|
| **1. Query Throughput** | `GET /api/v1/sessions?spotId=1` (3 inst, live Redis stock) | **4,809.6 RPS** | 19.47 ms | 61.76 ms | **88.65 ms** | **0.00%** | P99 <= 200ms **MET**; 10k RPS peak **NOT MET** (8-core single-host CPU ceiling) |
| **1. Query Throughput (1M-Row DB)** | `GET /api/v1/orders?page=0&size=10` (3 inst, indexed scan over 1M+ rows) | **1,489.9 RPS** | 36.85 ms | 108.99 ms | **167.12 ms** | **0.00%** | P99 <= 200ms **MET** |
| **2. Rush Acceptance Throughput** | `POST /api/v1/orders/rush` (Hot 1-session 1,000 RPS, Run 2 / Run 3) | **999.8 – 999.9 RPS** | 2.84–3.22 ms | 12.30–12.70 ms | **16.64 – 21.29 ms** | **0.00%** | 1,000 RPS hot rush **MET**; P99 <= 500ms **MET** |
| **3. Final DB Order Persistence Throughput** | RabbitMQ -> MySQL ACID (`ticket_orders` + `ticket_sessions` + `stock_ledger` + `outbox_events`, `sync_binlog=1`, `trx_commit=1`) | **88.8 ord/s** (1 hot session) / **103.0 – 161.5 ord/s** (5 sessions) | — | — | — | **0 violations** | Bounded by single-host WSL2 VHDX fsync + single hot InnoDB row X-lock serialization |

## 3. Complete Benchmark Suite Results (Raw Data Summary)

### 3.1 Single-Endpoint Baselines & Single-Instance vs 3-Instance Comparison

| Test Case | Instances | Requests | Actual RPS | P50 (ms) | P95 (ms) | P99 (ms) | Unexpected Err | Peak App CPU / Mem | Peak MySQL Conn | Peak Redis Ops/s |
|---|---|---:|---:|---:|---:|---:|---:|---|---:|---:|
| `01a_baseline_spots_3inst` | 3 (`:80`) | 55,910 | **3,653.7** | 95.62 | 208.45 | 275.67 | 0 (0.00%) | 417.6% / 699 MiB | 43 | 18,169 |
| `01b_baseline_sessions_1inst` | 1 (`:81`) | 73,094 | **4,872.2** | 9.55 | 49.83 | 77.93 | 0 (0.00%) | 587.1% / 729 MiB | 45 | 25,071 |
| `01c_baseline_sessions_3inst` | 3 (`:80`) | 72,313 | **4,809.6** | 19.47 | 61.76 | 88.65 | 0 (0.00%) | 326.1% / 651 MiB | 48 | 25,118 |
| `01d_baseline_orders_1M_table_3inst` | 3 (`:80`) | 22,373 | **1,489.9** | 36.85 | 108.99 | 167.12 | 0 (0.00%) | 356.6% / 655 MiB | 116 | 5,999 |
| `01e_baseline_rush_1inst` (2k burst) | 1 (`:81`) | 2,900 | **147.7** | 335.21 | 15,001.5 | 15,004.4 | 450 (15.52%) | 473.0% / 766 MiB (OOM/GC wall) | 117 | 11,277 |
| `01f_baseline_rush_3inst` (2k burst) | 3 (`:80`) | 19,026 | **1,088.4** | 3.75 | 86.59 | 127.75 | 76 (0.40%) | 370.0% / 718 MiB | 117 | 19,942 |

**Single-Instance vs 3-Instance Analysis**:
- For lightweight cache-backed reads (`/sessions`), 1 Java 21 virtual-thread instance already saturates the single-host 8-core loop (~4.8k RPS); 3 instances spread per-instance CPU from `587%` down to `326%` and memory from `729 MiB` down to `651 MiB`.
- For stateful write/AMQP-confirm admission (`/orders/rush` under 2,000 RPS burst), a single 768 MiB instance hits its memory ceiling (`766.1 / 768 MiB`) and collapses to `147.7 RPS` (`P99 = 15s`, `15.5%` timeout errors), whereas 3 instances achieve **7.4x higher throughput (`1,088.4 RPS`)** and **117x lower P99 latency (`127.75ms`)**.

### 3.2 Hot-Stock Flash-Sale Contention (1,000 RPS Target, Repeated 3 Times)

Each run provisioned a fresh single hot session with exact `total_stock = 3,000` and fired `1,000 RPS x 12s` (~12,000 concurrent rush requests):

| Repeat | Actual RPS | Accepted (`202`) | Sold Out (`409`) | Unexp Err | Accept P50 (ms) | Accept P95 (ms) | Accept P99 (ms) | DB Persisted | DB Persist TPS | Stock Violations | Peak RMQ Ready |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| **Run 1** *(backlog from `01f` draining ahead in FIFO)* | 490.3 | 3,000 | 8,981 | 20 (0.17%) | 2.55 | 10.46 | 16.83 | *(drained after 180s)* | — | **0** | 10,303 |
| **Run 2** | **999.9** | **3,000** | **9,001** | **0 (0.00%)** | 3.22 | 12.70 | **16.64** | **3,000 / 3,000** | 22.8 ord/s *(tail of run1)* | **0** | 12,387 |
| **Run 3** *(clean queue)* | **999.8** | **3,000** | **9,000** | **0 (0.00%)** | 2.84 | 12.30 | **21.29** | **3,000 / 3,000** | **88.8 ord/s** | **0** | 2,642 |

### 3.3 Mixed Business Workload 70/20/10 (Repeated 3 Times)

Target: 70% queries (spots + live sessions + 1M-row user order history), 20% rush order creation, 10% lifecycle mutations across 5 sessions (`2,000` stock each = `10,000` total):

| Repeat | Total Reqs | Actual RPS | Overall P50 (ms) | Overall P95 (ms) | Overall P99 (ms) | Query P99 (ms) | Rush P99 (ms) | Unexp Err | DB Persisted | DB Persist TPS | Stock Violations | Peak MySQL CPU / Conn | Peak Redis Ops/s |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---|---:|
| **Run 1** | 57,990 | **2,804.3** | 31.48 | 117.68 | 204.43 | 182.13 | 288.07 | **0 (0.00%)** | 8,377 | **161.5 ord/s** | **0** | 114.2% / 120 | 15,947 |
| **Run 2** | 63,528 | **3,058.6** | 11.44 | 56.44 | 92.30 | 75.24 | 141.26 | **0 (0.00%)** | 8,831 | **104.5 ord/s** | **0** | 141.7% / 117 | 19,105 |
| **Run 3** | 63,957 | **3,089.7** | 8.95 | 53.65 | 84.03 | 59.65 | 112.36 | **0 (0.00%)** | 8,849 | **103.0 ord/s** | **0** | 109.0% / 115 | 18,795 |

*(Note: During the 1,500 RPS high-arrival mixed runs above, RabbitMQ queue wait exceeded the initial 600ms lifecycle poll timeout after the first ~20–60 VUs, so an additional balanced full-lifecycle verification test `07_mixed_70_20_10_full_lifecycle` was executed at sustainable persistence rate to benchmark full end-to-end Payment + HMAC Callback + Cancel + Refund throughput under k6; see Section 3.7 below.)*

### 3.4 Stepped Ramp-Up Test (500 -> 10,000 RPS Hardware Ceiling Discovery)

- **Configuration**: 60s ramp (`500 -> 1,500 -> 3,000 -> 5,000 -> 8,000 -> 10,000 RPS`, 70% queries / 30% rush across 5 sessions).
- **Measured Result**: `211,166` completed requests, average **`3,515.2 RPS`** (`21,312` dropped k6 iterations once single-host 8-core CPU saturated above ~3.5k–4.8k RPS), **P50 `14.55ms`**, **P95 `64.59ms`**, **P99 `98.05ms`** (Query P99 `95.87ms`, Rush P99 `103.44ms`), **0 unexpected errors (0.00%)**, `52,719` clean `409 SOLD_OUT` rejections, exact **`10,000 / 10,000` orders persisted** at `96.5 ord/s`, **`0` stock conservation violations**, peak Redis **`39,305 ops/s`** (`49.5 MB` RAM).

### 3.5 Sustained Stability (Soak) Test (90 Seconds Continuous Load)

- **Configuration**: Continuous 90s mixed workload (`TOTAL_RPS=1,000`, 5 sessions x 4,000 stock).
- **Measured Result**: **`170,071` HTTP requests** at **`1,889.6 RPS`** sustained, **P50 `4.43ms`**, **P95 `38.93ms`**, **P99 `62.85ms`** (Query P99 `16.68ms`, Rush P99 `99.73ms`), **0 unexpected errors (0.00%)**, **`20,018` orders persisted** (`102.1 ord/s`, `0` violations). Memory plateaued stably (`753.8 MiB / 768 MiB` app, `852.6 MiB / 1.76 GiB` MySQL, `70.5 MiB` Redis), confirming zero connection leaks (`myConn <= 92`) and zero memory leaks.

### 3.6 Fault-Recovery Load Test (Hard Kill `app-2` + Restart `redis` Mid-Load)

- **Configuration**: `250 RPS x 35s` continuous queries + rush bookings while `docker kill -s KILL ticketing-app-2` executed at `t=8s` and `docker start ticketing-app-2` + `docker restart ticketing-redis` executed at `t=18s`.
- **Measured Result**:
  - Total requests: `8,417` (`240.3 RPS`), **P50 `4.27ms`**, **P95 `56.46ms`**, **P99 `2,002.29ms`** (during the brief Redis restart).
  - Queries: **`5,131 / 5,131` succeeded (`0` query errors!)**.
  - Rush orders: **`3,254` accepted (`202`)**, **`32` gracefully degraded (`503`)** during the ~1.5s Redis reboot, **`0` HTTP 500 internal errors**.
  - Consistency & Recovery: All **`3,254 / 3,254` accepted orders persisted** in MySQL (`0` lost orders, `0` stock conservation violations). Post-benchmark reconciliation (`REC256643179292405760`, scanning `272` sessions & `85,726` recent orders in `0.67s`) detected **`27` transient Redis anomalies** (`26` stale in-flight markers + `1` Redis stock drift from the hard kill/restart) and **auto-repaired `27 / 27` (`100%`)**.

### 3.7 Balanced Full-Lifecycle Mixed Workload Verification (`07_mixed_70_20_10_full_lifecycle`)

To complement the high-rate mixed runs (`03_mixed_70_20_10_run1..3`) where deep RabbitMQ queues exceeded the initial 600ms lifecycle poll timeout, an additional 25s balanced mixed run (`TOTAL_RPS=500`, 5 sessions x `2,000` stock, 3.2s poll budget, round-robin VU lifecycle branching) verified full end-to-end **Query + Rush + Signed HMAC Payment Callback + Cancel + Refund** under k6:
- **Throughput & Reliability**: **`35,915` HTTP requests** (`1,203.4 RPS`), **0 unexpected errors (0.00%)**, `11,251 / 11,251` k6 checks passed (`100%`).
- **Completed Business Transactions Under Load**: `8,751` queries, `2,500` direct rush orders + `622` lifecycle rush orders (`3,122` total persisted orders in MySQL, `0` stock conservation violations), **`43` real HMAC-verified payments (`PAID`)**, **`16` order cancellations (`CANCELLED`)**, and **`18` full refunds (`REFUNDED`)**.
- **Consistent Snapshot MySQL Audit (`sessions 326..330`)**:
  - `326`: `total=2000, available=1379, reserved=611, sold=10` (`ord_pending=611, ord_sold=10`, ledger `RESERVE=626, CONFIRM_SOLD=10, RELEASE_CANCEL=5`).
  - `327`: `total=2000, available=1380, reserved=615, sold=5` (`ord_pending=615, ord_sold=5`).
  - `328`: `total=2000, available=1391, reserved=609, sold=0` (`ord_pending=609, ord_sold=0`, ledger `RESERVE=620, CONFIRM_SOLD=4, RELEASE_CANCEL=7, RELEASE_REFUND=4`).
  - `329`: `total=2000, available=1385, reserved=609, sold=6` (`ord_pending=609, ord_sold=6`).
  - `330`: `total=2000, available=1377, reserved=619, sold=4` (`ord_pending=619, ord_sold=4`).
  - Global MySQL `conservation_violations = 0`.

## 4. Iterative Bottleneck Discovery & Tuning Record (Real Engineering Loop)

1. **MySQL Mount Permission Silent Ignore**: Discovered `World-writable config file '/etc/mysql/conf.d/custom.cnf' is ignored` under WSL NTFS mounts -> migrated tuning parameters to explicit `docker-compose.yml` MySQL command flags and verified active `innodb_buffer_pool_size=1G`, `max_connections=500`, `innodb_flush_log_at_trx_commit=1`, `sync_binlog=1`.
2. **RabbitMQ Memory Watermark Flow Control**: Under initial high-concurrency rush testing, RabbitMQ hit its default 40% watermark on 640M (`256 MB`), triggering `system_memory_high_watermark` and blocking publishers -> raised container limit to `1024M` with `vm_memory_high_watermark=0.7`.
3. **24-Way InnoDB Hot-Row Lock Thrashing**: Initial `8 consumers x 3 replicas = 24` consumers fighting for one hot `ticket_sessions` row caused `Lock wait timeout exceeded` and `406 TIMEOUT WAITING FOR ACK` -> converged to `2..3 consumers/replica (prefetch=10)`, eliminating lock-wait timeouts and stabilizing hot-stock drain cleanly.
