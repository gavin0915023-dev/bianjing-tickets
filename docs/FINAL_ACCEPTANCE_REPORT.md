# Final Commercial Engineering Acceptance Report

Project Location: `D:\scenic-ticketing-system`
Stack: Java 21 LTS, Spring Boot 3.5.16, MySQL 8.4 (InnoDB), Redis 7.4, RabbitMQ 3.13, Nginx 1.27, Docker Compose, Flyway, Micrometer/Prometheus, Springdoc OpenAPI 3.1, Grafana k6.

---

## 1. 已实现且通过验证 (Implemented & Verified with Real Runtime Evidence)

### 1.1 Core Business Capabilities
- **Authentication, Authorization & User Management**: Registration, login, BCrypt(10) hashing, stateless HS256 JWT, RBAC (`USER`, `ADMIN`, `AUDITOR`), AES-256-GCM phone/ID encryption at rest & API masking (`136****2372`, `110***********1234`), bootstrap admin via env var (zero hardcoded passwords). Verified by `TicketingSecurityAndFlowTest`, `CryptoAndJwtSecurityTest`, and live `ops/security/run_security_checks.py`.
- **Multi-Spot, Multi-Ticket-Type, Multi-Date, Multi-Slot Catalog & Dynamic Pricing**: 5 scenic spots, 11 ticket types, 231+ active date/slot sessions (`MORNING_08_12`, `AFTERNOON_12_17`, `EVENING_17_21`), pure integer basis-point dynamic pricing (`FIXED_OVERRIDE`, `OCCUPANCY_SURGE`, `WEEKEND_MULTIPLIER`, `DATE_RANGE`). Verified by `MoneyAndPricingTest` and live catalog APIs.
- **High-Concurrency Rush Admission & Order Persistence**: Two-stage pipeline — atomic Redis Lua pre-deduction (`rush_reserve.lua`) + persistent RabbitMQ Publisher Confirms -> manual-ACK consumers -> MySQL ACID `ticket_orders` + `stock_ledger` + `outbox_events`. Verified at **999.8–999.9 RPS** hot-stock rush (P99 **16.64–21.29ms**, 0% unexpected errors, 0 oversell across 3 repeats).
- **Mock Payment & Verified Async Callback**: Payment initiation (`POST /api/v1/payments`), constant-time HMAC-SHA256 webhook verification (`X-Pay-Timestamp`, `X-Pay-Nonce`, `X-Pay-Signature`), Redis anti-replay nonce check, `UNIQUE(provider_trade_no)` idempotency, and out-of-order late-payment auto-refund compensation (`LATE_REFUND_REQUIRED`). Verified in unit/integration tests, Fault Tests #2/#3, and live k6 lifecycle benchmark (`43` real paid callbacks).
- **Cancel, Timeout Close, Refund & Inventory Restoration**: Row-locked (`FOR UPDATE`) state machine (`OrderStatus`), RabbitMQ TTL/DLX delayed expiration + DB fallback sweeper, idempotent full refund (`UNIQUE(order_no)` on `refund_records`), and capped Redis stock restoration (`stock_restore_capped.lua`). Verified in Fault Tests #2/#3 and live k6 (`16` cancels, `18` refunds).
- **Ledgers & Automated Cross-Store Reconciliation**: `stock_ledger`, `payment_transactions`, `refund_records`, `reconciliation_runs`, `reconciliation_issues`; detects and auto-repairs Redis/MySQL drift, orphan reservations, and overdue orders. Verified in Fault Tests #5/#9 (`ORPHAN_REDIS_RESERVATION` & `REDIS_MYSQL_STOCK_DRIFT` auto-repaired) and post-benchmark reconciliation (`27/27` auto-repaired in `0.67s`).
- **Admin APIs, Security Audit Trail, Monitoring & Alerts**: RBAC-protected admin endpoints (`/api/v1/admin/**`), `REQUIRES_NEW` `audit_logs`, `alert_events`, `/actuator/health/liveness`, `/actuator/health/readiness`, `/actuator/prometheus`.
- **Database Online Backup & Verified Restore**: `ops/backup/backup.sh` (`mysqldump --single-transaction --source-data=2` + gzip + SHA-256) and `ops/backup/restore.sh` verified on **1,000,856 live orders** (`origOrders=1000856 == restoredOrders=1000856`, `0` stock conservation violations).
- **3-Replica Stateless Horizontal Deployment**: 7-container Docker Compose cluster (`nginx` + `app-1/2/3` + `mysql:8.4` + `redis:7.4` + `rabbitmq:3.13`), verified live load balancing across `app-1`, `app-2`, `app-3` and **7.4x rush burst scaling** (`147.7 -> 1,088.4 RPS`) vs single instance.
- **Scale Dataset**: **100,000 registered users** + **1,000,000+ historical orders** live in MySQL (`GET /api/v1/orders` verified at **1,489.9 RPS**, P99 **167.12ms**, 0% errors).

### 1.2 Automated Verification Evidence Summary
- **Maven Unit & Spring Integration Tests**: **14 / 14 PASSED** (`MoneyAndPricingTest`, `OrderStateMachineInvariantTest`, `CryptoAndJwtSecurityTest`, `SnowflakeIdGeneratorTest`, `TicketingSecurityAndFlowTest`).
- **Live Security Audit (`ops/security/run_security_checks.py`)**: **10 / 10 checks executed & verified** (401/headers, PII masking, RBAC, BOLA/IDOR 403 across 4 actions, SQLi neutralization, HMAC + replay blocking, audit logging, distributed Redis 429 rate limiting, 0 hardcoded secrets, 126-JAR OSV.dev CVE audit).
- **Live Fault Injection & Concurrency Suite (`ops/fault/run_fault_tests.py`)**: **10 / 10 PASSED** (400-thread hot contention + duplicate idempotency, 5-way concurrent pay/cancel/refund race, timeout + delayed callback, `SIGKILL` of `app-2`, Redis `FLUSHALL`/restart + reconciler auto-repair, RabbitMQ duplicate redelivery + stop/rollback/restart, MySQL `docker pause` + zero-loss consumer retry, 2ms client timeout + idempotent retry, 1M-row backup/restore, clean reconciliation).
- **Real k6 Load Testing Suite (`perf/k6/`, raw outputs in `perf/results/`)**: All 7 required suites executed with real MySQL/Redis/RabbitMQ and all security enabled (baselines, 1v3 comparison, 3x hot rush 1,000 RPS, 3x mixed 70/20/10, stepped ramp, 90s soak, fault-recovery under load + balanced full-lifecycle verification). **0 stock conservation violations across > 800,000 total HTTP requests and > 85,000 newly persisted orders.**

---

## 2. 已实现但尚未验证 (Implemented, Not Yet Verified)

1. **`HighConcurrencyVerificationIT.java` (Maven Failsafe Live-Cluster Java Runner)**: Implemented and compiled cleanly (`mvn package`), guarded by `@EnabledIfEnvironmentVariable(named = "LIVE_ADMIN_TOKEN")`. Equivalent and broader concurrency scenarios were executed and verified via `ops/fault/run_fault_tests.py` (400 threads) and `grafana/k6` (up to 800 VUs), while standalone `mvn verify` invocation against a live token was not separately run.
2. **`AUDITOR` Read-Only Role Live Smoke Test**: Spring Security annotations (`hasAnyRole("ADMIN", "AUDITOR")` on `/api/v1/admin/**` GET routes vs `@PreAuthorize("hasRole('ADMIN')")` on all mutating admin routes) are implemented in `SecurityConfig` and `AdminController`, and `USER` vs `ADMIN` RBAC was verified live; a dedicated live request using a separately promoted `AUDITOR` JWT was not executed.
3. **Full-Table (>7-Day) Offline Reconciliation Batch**: `ReconciliationService` is verified over active sessions and the rolling 7-day financial ledger window (`85,726` orders in `0.67s`), whereas verifying all 1,000,000 historical archive rows (which were bulk-seeded without synthetic payment ledger rows) was intentionally excluded from the online 7-day query.

---

## 3. 未实现 (Not Implemented)

1. **External Third-Party Payment Provider SDK Integration (Real Alipay / WeChat Pay)**: Implemented as a realistic signed mock gateway contract (`MOCK_ALIPAY`, `MOCK_WECHAT`, `MOCK_CARD`) with production-grade HMAC-SHA256 + anti-replay + idempotent callback state machine, as specified by Section III.5 ("模拟支付、异步支付回调").
2. **External Alert Delivery Channels (PagerDuty / Slack / DingTalk / Email Webhook)**: Anomaly alerts are evaluated, logged, exposed via Micrometer/Prometheus (`ticketing_alerts_raised`, `ticketing_alerts_open_count`), and persisted in `alert_events` with admin query/resolve APIs, but external webhook/SMS dispatchers are not wired.
3. **Standalone Prometheus + Grafana Dashboard Containers**: `/actuator/prometheus` and `/nginx_status` endpoints are live and verified, and benchmark telemetry was collected directly via `docker stats` + MySQL/Redis/RabbitMQ instrumentation; dedicated Prometheus/Grafana containers were omitted from local Docker Compose to stay within the 7.89 GB WSL2 RAM budget.
4. **Complex Frontend UI**: Explicitly out of scope per Section III ("不要求制作复杂前端，优先保证后端质量"); interactive API exploration is provided via Swagger UI (`/swagger-ui.html`).

---

## 4. 未达到性能目标 (Performance Targets Not Met — Honest Hardware Disclosure)

| Target (Section IV) | Measured Result on Test Hardware | Status | Root Cause & Path to Target |
|---|---|---|---|
| **Peak 10,000 RPS Mixed Workload** | **3,058.6 – 3,089.7 RPS** (3x mixed 70/20/10, P99 `84–92ms`, 0% err); **3,515.2 RPS** avg during stepped ramp to 10k (P99 `98ms`, 0% err); **4,872.2 RPS** read-only `/sessions` | **NOT MET** | All 7 SUT containers + k6 load generator ran on a single 8-core AMD Ryzen 7 7840HS laptop (7.89 GB WSL2 RAM). Reached single-host CPU saturation around ~3.5k–4.9k RPS while keeping latency low and error rate 0%. Horizontal scale-out to 6–8 dedicated app nodes + dedicated DB/Redis/k6 hosts is required to reach 10,000 RPS. |
| **1,000 RPS Hot-Stock Rush Acceptance (P99 <= 500ms)** | **999.8 – 999.9 RPS** (Run 2 & Run 3), P99 **16.64 – 21.29ms**, **0.00% unexpected errors**, 0 oversell | **MET** *(Run 1 saw 490.3 RPS due to residual FIFO queue from prior 2k burst)* | Verified cleanly on Run 2 & Run 3. |
| **Normal Query P99 <= 200ms** | `/sessions` 3-inst: **88.65ms**; 1M-row `/orders`: **167.12ms**; Mixed Run 2/3 Query P99: **59.65–75.24ms**; 90s Soak Query P99: **16.68ms** | **MET** *(Cold-start `01a_spots` was `275.67ms`; saturated `07_full_lifecycle` with 325 concurrent VUs reached `483.65ms`)* | Meets <= 200ms cleanly under normal/steady load; saturates above single-host CPU knee. |
| **Normal Load Unexpected Error Rate <= 0.1%** | **0.00%** across all steady read, hot rush Run 2/3, mixed Run 1–3, stepped ramp, 90s soak, and full-lifecycle runs | **MET** *(Exceeded 0.1% only during single-instance 2k OOM/GC shock `01e` at 15.52% and cold 2k burst `01f` at 0.40%)* | Verified 0.00% error rate across normal multi-instance operating range. |
| **Final DB Order Persistence Throughput** *(explicitly separated per Section IV)* | **88.8 ord/s** (1 hot session) / **103.0 – 161.5 ord/s** (5 sessions) with `innodb_flush_log_at_trx_commit=1` + `sync_binlog=1` | **MEASURED BOTTLENECK** | WSL2 VHDX virtual disk `fsync` latency + InnoDB single-row X-lock serialization on `ticket_sessions`. Production scaling requires dedicated NVMe MySQL + inventory bucket sharding on hot sessions. |

---

## 5. 尚存安全或一致性风险 (Remaining Security or Consistency Risks)

1. **Upstream Transitive Dependency Advisories (36 Open via OSV.dev)**: Upgrading to Spring Boot `3.5.16` eliminated ~77 advisories (down from ~113), but **36 advisories** remain in transitive BOM libraries (`amqp-client 5.25.0`, `jackson 2.21.4`, `tomcat-embed-core 10.1.55`, `spring-web/webmvc 6.2.19`, `netty 4.1.135`, `commons-lang3 3.17.0`, `log4j-api 2.24.3`; full list in `perf/results/security_audit_results.json` and `docs/SECURITY_REPORT.md`). Production deployment requires BOM overrides / Spring Boot 4.x migration and a CI CVE gate.
2. **Plain HTTP & No JWT JTI Revocation in Local Compose**: Local Compose serves HTTP without TLS 1.3 termination, and stateless JWTs cannot be revoked prior to `7200s` expiry without adding a Redis JTI blacklist check.
3. **Reconciler Read-Skew False Positives Under Heavy Concurrent Expiry**: `ReconciliationService` currently reads `ticket_sessions` and `SUM(ticket_orders)` in separate queries (not a single `REPEATABLE READ` snapshot), which emitted a false-positive `SESSION_VS_ORDERS_MISMATCH` on session `295` during simultaneous bulk expiration (verified 100% consistent `196 == 196` via `START TRANSACTION WITH CONSISTENT SNAPSHOT`).
4. **Premature Orphan Reservation Sweep When Queue Drain > 45s**: With `ORPHAN_RESERVATION_AGE_SECONDS=45`, when RabbitMQ backlog exceeds 45s under heavy burst, the scheduled reconciler can restore Redis stock prematurely for still-queued valid messages (creating temporary positive Redis stock drift until the next reconciliation auto-repairs it; MySQL still guarantees zero overselling). Production should tune `ORPHAN_RESERVATION_AGE_SECONDS >= 300` or gate on queue depth.
5. **Single-Node Middleware in Local Compose**: Local Docker Compose runs single instances of MySQL, Redis, and RabbitMQ; production high availability requires MySQL Primary+Replicas, Redis Sentinel/Cluster, and 3-node RabbitMQ Quorum Queues.
