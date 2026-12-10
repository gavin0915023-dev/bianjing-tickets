# Database Design & Indexing Strategy

Engine: **MySQL 8.4 (InnoDB, `utf8mb4_0900_ai_ci`)**
Migrations: **Flyway** (`src/main/resources/db/migration/V1__init_schema.sql`, `V2__seed_reference_catalog.sql`)
Durability: `innodb_flush_log_at_trx_commit=1`, `sync_binlog=1`, ROW-format binary logs enabled.

## 1. Schema Overview & Hard Constraints

| Table | Purpose | Key Constraints & Invariants |
|---|---|---|
| `users` | Registered users (100k+ scale) | `UNIQUE(username)`, `UNIQUE(phone_hash)`. Passwords BCrypt(10); phones stored encrypted (`AES-256-GCM`) + masked (`138****1234`). |
| `scenic_spots` | Scenic attractions | `UNIQUE(code)`, indexed on `(city, status)`. |
| `ticket_types` | Ticket variants per spot | `FK(spot_id)`, `CHECK(base_price_cents >= 0)`, `CHECK(max_per_order BETWEEN 1 AND 20)`. |
| `ticket_sessions` | Spot x TicketType x Date x TimeSlot inventory & price | `UNIQUE(spot_id, ticket_type_id, visit_date, slot_code)`, `CHECK(available_stock + reserved_stock + sold_stock = total_stock)`, non-negative checks on all stock counters. |
| `pricing_rules` | Dynamic pricing policies | Supports `FIXED_OVERRIDE`, `OCCUPANCY_SURGE`, `DATE_RANGE`, `WEEKEND_MULTIPLIER` in integer basis points (`1000..50000`). |
| `ticket_orders` | Orders (1M+ historical scale) | `UNIQUE(order_no)`, `UNIQUE(user_id, idempotency_key)`, `UNIQUE(reservation_token)`, `CHECK(total_amount_cents = unit_price_cents * quantity)`, `CHECK(refunded_amount_cents <= paid_amount_cents)`. |
| `stock_ledger` | Append-only inventory mutation log | `UNIQUE(reservation_token, change_type)` guarantees at-most-once reserve/confirm/release per order token. |
| `payment_transactions` | Payment ledger & webhook audit | `UNIQUE(payment_no)`, `UNIQUE(provider_trade_no)`, `UNIQUE(order_no, idempotency_key)`, `CHECK(amount_cents > 0)`. |
| `refund_records` | Refund settlement ledger | `UNIQUE(refund_no)`, `UNIQUE(order_no)`, `UNIQUE(provider_refund_no)`, `UNIQUE(order_no, idempotency_key)`. |
| `outbox_events` | Transactional Outbox for MQ | `UNIQUE(event_id)`, `(status, next_retry_at)` index claimed across replicas via `FOR UPDATE SKIP LOCKED`. |
| `reconciliation_runs` / `reconciliation_issues` | Automated reconciliation history | Records every run's scope, discrepancies, and repair outcomes. |
| `audit_logs` | Security & admin audit trail | Persisted in `REQUIRES_NEW` transactions so rejected unauthorized/tampered attempts survive outer rollbacks. |
| `alert_events` | System & security anomaly alerts | Tracks open/resolved operational and fraud alerts. |

## 2. High-Concurrency Indexing & Lock Ordering

- **1M-Row Order Queries**: `idx_orders_user_created (user_id, created_at DESC)` serves paginated user order history (`GET /api/v1/orders`) via direct index range scan without filesort.
- **Timeout Sweeping**: `idx_orders_status_expire (status, expire_at)` enables O(log N) lookup of overdue `PENDING_PAYMENT` orders.
- **Reconciliation Aggregation**: `idx_orders_session_status (session_id, status)` supports fast per-session stock-vs-order verification.
- **Deadlock Prevention**: Every multi-table write transaction follows a strict canonical lock hierarchy:
  1. `ticket_orders` (`SELECT ... FOR UPDATE`)
  2. `ticket_sessions` (atomic conditional `UPDATE`)
  3. `payment_transactions` / `refund_records` / `stock_ledger`

## 3. Backup & Recovery Design

- Online consistent backup via `ops/backup/backup.sh` using `mysqldump --single-transaction --quick --routines --triggers --events --source-data=2` compressed with gzip and paired with a SHA-256 checksum file.
- Verified restore via `ops/backup/restore.sh`, which validates the SHA-256 digest before streaming into MySQL and immediately runs post-restore row-count and stock-conservation checks (`available + reserved + sold = total`).
