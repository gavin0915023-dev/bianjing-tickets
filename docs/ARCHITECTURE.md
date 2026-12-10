# Scenic Ticketing Distributed Transaction System — Architecture

## 1. Architectural Pattern & Technology Justification

The system is designed as a **horizontally scalable stateless Modular Monolith** deployed as **3+ identical Java 21 / Spring Boot 3.4 replicas** behind **Nginx** (`least_conn` + HTTP/1.1 keepalive pooling).

Why a stateless modular monolith instead of premature microservices?
- **ACID Local Transactions**: Order persistence, inventory ledger updates, payment settlement, refund settlement, and outbox event insertion execute inside single-database MySQL 8 InnoDB ACID transactions — eliminating 2PC/Saga complexity and network hop failures on financial state transitions.
- **Independent Horizontal Scaling**: Every application replica (`app-1`, `app-2`, `app-3`) holds zero authoritative session or inventory state. Shared state lives exclusively in MySQL 8.4, Redis 7.4, and RabbitMQ 3.13.
- **Explicit Separation of Throughput Tiers**:
  1. **Query Path**: Stateless JWT verification -> Redis distributed token-bucket rate limiter -> Caffeine micro-cache (3s TTL for static catalog metadata only) + Redis `MGET` live stock pipeline -> MySQL indexed queries for user order history.
  2. **Rush Admission Path (`POST /api/v1/orders/rush`)**: Stateless JWT -> Redis rate limiter -> **Atomic Redis Lua script (`rush_reserve.lua`)** checking idempotency, decrementing stock, and recording an orphan-detection ZSET marker -> **Persistent RabbitMQ publish with Publisher Confirms** -> HTTP `202 Accepted`. If MQ publish fails or NACKs, `rush_rollback.lua` immediately restores Redis stock and returns `503 Service Unavailable`.
  3. **Authoritative Order Persistence Path (`OrderCreateConsumer`)**: RabbitMQ manual-ACK consumers across all 3 replicas execute MySQL conditional SQL (`WHERE available_stock >= :qty AND sale_status = 'ON_SALE'`), persist `ticket_orders`, append `stock_ledger`, and write a `Transactional Outbox` row for delayed order timeout close.

### Additional Mature Components Introduced (with Rationale)
| Component | Purpose | Rationale |
|---|---|---|
| **Flyway** | Versioned SQL migrations | Deterministic schema evolution & constraint enforcement (`V1`, `V2`). |
| **Caffeine** | 3-second L1 micro-cache | Absorbs read amplification on static scenic spot & ticket-type metadata without caching mutable stock decisions. |
| **JJWT (0.12.6)** | Stateless HS256 JWT | Microsecond token verification with zero DB round-trip per API call. |
| **Springdoc OpenAPI** | OpenAPI 3.0 generation | Live machine-readable contract exported directly from runtime controllers (`docs/OPENAPI.json`). |
| **Micrometer + Actuator** | Prometheus metrics & health probes | Standard `/actuator/health/liveness`, `/actuator/health/readiness`, and `/actuator/prometheus` observability. |

## 2. Core Data Flow & Topology

```
                 +-----------------------------------+
                 |     Clients / Load Generator      |
                 +-----------------+-----------------+
                                   | HTTP/1.1
                                   v
                 +-----------------------------------+
                 |  Nginx 1.27 (least_conn, keepalive|
                 |  256, max_fails=3 fail_timeout=5s)|
                 +-----+-----------+-----------+-----+
                       |           |           |
           +-----------+     +-----+-----+     +-----------+
           v                 v           v                 v
     +-----------+     +-----------+     +-----------+
     |   app-1   |     |   app-2   |     |   app-3   |   (Java 21 Virtual Threads,
     | workerId=1|     | workerId=2|     | workerId=3|    Stateless Spring Boot 3.4)
     +--+--+--+--+     +--+--+--+--+     +--+--+--+--+
        |  |  |           |  |  |           |  |  |
        |  |  +-----------+--+--+-----------+  |  |
        |  |                 |                 |  |
        v  |                 v                 |  v
+----------+----+   +--------+--------+   +----+------------+
|  Redis 7.4    |   |  RabbitMQ 3.13  |   |   MySQL 8.4     |
| - Lua stock   |   | - order.create  |   | - InnoDB ACID   |
| - Rate limit  |   | - create.dlq    |   | - CHECK constr. |
| - Idempotency |   | - timeout.delay |   | - Outbox table  |
| - Nonces      |   | - timeout.exec  |   | - Stock ledger  |
| (AOF,noevict) |   | (Durable, Conf) |   | (binlog, sync=1)|
+---------------+   +-----------------+   +-----------------+
```

## 3. Provable Business Invariants & Defense-in-Depth

| Invariant | Primary Guard | Database / Backstop Guard | Recovery Mechanism |
|---|---|---|---|
| **No Overselling** | Atomic Redis Lua `stock >= qty` check & `DECRBY` | Conditional SQL `available_stock >= :qty` + MySQL 8 `CHECK (available_stock >= 0 AND available_stock + reserved_stock + sold_stock = total_stock)` | If Redis drifts or flushes, MySQL rejects excess orders as `FAILED` and re-syncs Redis stock. |
| **No Lost Stock** | Immediate `rush_rollback.lua` on MQ publish failure; manual ACK in consumer | Append-only `stock_ledger` with `UNIQUE(reservation_token, change_type)` prevents double-deduction or double-release | `ReconciliationService` sweeps expired Redis ZSET orphan reservations (>45s without DB order) and restores stock; DB fallback sweeper closes overdue `PENDING_PAYMENT` orders. |
| **No Duplicate Orders** | Redis Lua `idem:order:{uid}:{key}` lookup | `UNIQUE(user_id, idempotency_key)` and `UNIQUE(reservation_token)` on `ticket_orders` | Expired Redis idem retries caught at DB layer roll back extra Redis pre-deduction. |
| **No Double Credit on Payment** | Constant-time HMAC-SHA256 + timestamp window + Redis single-use nonce | `UNIQUE(provider_trade_no)` + `SELECT ... FOR UPDATE` on `ticket_orders` | Gateway retries (new nonce, same `provider_trade_no`) return idempotent `200 OK`; distinct duplicate charges record `LATE_REFUND_REQUIRED` + alert. |
| **No Double Refund** | Row-locked `ticket_orders` state check (`PAID` only) | `UNIQUE(order_no)` and `UNIQUE(order_no, idempotency_key)` on `refund_records` | Duplicate requests return existing refund record (`idempotentReplay=true`) with zero extra stock restore. |
| **No Illegal State Transitions** | `OrderStatus` strict FSM + `FOR UPDATE` row lock (consistent lock order: `ticket_orders` -> `ticket_sessions`) | Terminal states (`CANCELLED`, `EXPIRED`, `REFUNDED`, `FAILED`) allow zero outgoing transitions | Late/out-of-order payment callbacks on `CANCELLED`/`EXPIRED` orders never resurrect the order; recorded as `LATE_REFUND_REQUIRED` with automatic refund compensation. |
| **Exact Financial Precision** | Integer minor units (`long` cents/fen) + `Math.multiplyExact` + basis-point integer pricing | `BIGINT` columns + `CHECK (total_amount_cents = unit_price_cents * quantity)` | Unit test verifies zero `float`/`double` fields on all financial entity classes. |
| **Cross-Store Consistency** | Post-commit hooks (`TransactionSynchronization.afterCommit`) | MySQL is authoritative source of truth | Scheduled & on-demand `ReconciliationService` detects and auto-repairs Redis/MySQL stock drift, orphan reservations, and overdue orders, persisting audit runs to `reconciliation_runs` & `reconciliation_issues`. |

## 4. Module Boundaries

- `com.scenic.ticketing.auth`: Registration, login, BCrypt hashing, AES-256-GCM PII encryption, bootstrap admin runner.
- `com.scenic.ticketing.catalog`: Multi-spot, multi-ticket-type, multi-date/slot catalog and basis-point dynamic pricing engine.
- `com.scenic.ticketing.inventory`: Redis Lua atomic coordinator (`RedisStockService`) and append-only `stock_ledger`.
- `com.scenic.ticketing.order`: Rush admission (`OrderRushService`), DB persistence (`OrderPersistenceService`), RabbitMQ consumers, Transactional Outbox (`OutboxRelayWorker` with `FOR UPDATE SKIP LOCKED`), cancel/expire lifecycle.
- `com.scenic.ticketing.payment`: Mock payment initiation and HMAC-verified async callback processor.
- `com.scenic.ticketing.refund`: Idempotent refund settlement and inventory restoration.
- `com.scenic.ticketing.reconciliation`: Cross-store inventory and financial ledger reconciler.
- `com.scenic.ticketing.security`: Stateless JWT filter, Redis token-bucket rate limiter, replay protection, AES-GCM/HMAC crypto.
- `com.scenic.ticketing.audit` & `monitoring` & `admin`: `REQUIRES_NEW` security audit logging, persistent alert events, Micrometer gauges, and RBAC-protected admin APIs.
