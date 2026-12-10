# Production Deployment Guide

## 1. Prerequisites & Secret Management

Never deploy with default or committed secrets. In production, inject secrets from a KMS / Vault / Kubernetes External Secrets operator:
- `JWT_SECRET` (>= 32 random bytes; rotate using dual-key support or short TTLs)
- `DATA_ENCRYPTION_KEY` (Base64-encoded 256-bit AES-GCM key for PII encryption at rest)
- `PAYMENT_WEBHOOK_SECRET` (shared HMAC-SHA256 secret with payment gateway)
- `MYSQL_PASSWORD`, `MYSQL_ROOT_PASSWORD`, `REDIS_PASSWORD`, `RABBITMQ_PASSWORD`, `ADMIN_BOOTSTRAP_PASSWORD`

Application startup enforces `AppProperties.validate()` (`strict-secret-validation=true`) and refuses to boot if any secret is missing or below minimum entropy length.

## 2. Recommended Production Topology (Target: 10,000 RPS Peak / 1,000 RPS Hot Rush)

Single-laptop Docker Compose cannot isolate CPU/IO contention between MySQL, Redis, RabbitMQ, Nginx, 3 JVMs, and load generators. For commercial production at 10,000 RPS peak:
- **Edge / Load Balancer**: Active-active L7 Nginx / Envoy or Cloud ALB with TLS 1.3 termination, keepalive upstream pooling, and per-IP WAF/DDoS filtering.
- **Application Tier**: 6–8 stateless Java 21 replicas across >= 2 Availability Zones (4 vCPU / 4 GB RAM each, HikariCP 25–30 connections per node, liveness/readiness probes wired to `/actuator/health/liveness` and `/actuator/health/readiness`).
- **MySQL 8.4**: Managed Primary + 2 Read Replicas (NVMe SSD, 16 vCPU / 64 GB RAM, `innodb_buffer_pool_size=40G`, `innodb_flush_log_at_trx_commit=1`, `sync_binlog=1`). Route read-heavy order history & admin reporting queries to read replicas while keeping all inventory/order/payment writes on primary. Partition `ticket_orders` by `created_at` monthly when volume exceeds 20M rows.
- **Redis 7.4**: Redis Sentinel or Cluster with AOF persistence (`appendonly yes`, `maxmemory-policy noeviction`), dedicated memory headroom, and TLS + ACL authentication.
- **RabbitMQ 3.13**: 3-node cluster with **Quorum Queues** (`x-queue-type: quorum`) for `ticket.order.create.queue` and `ticket.order.timeout.queue` so zero accepted orders are lost even on single broker node failure.
- **Observability & Alerting**: Scrape `/actuator/prometheus` into Prometheus + Alertmanager + Grafana; alert on HTTP 5xx > 0.1%, P99 > 200ms/500ms, RabbitMQ ready depth > 5,000, `ticketing_outbox_dead_count > 0`, `ticketing_reconciliation_unresolved_count > 0`, and `PAYMENT_WEBHOOK_SIGNATURE_INVALID` spikes.
- **Backup & DR**: Daily automated full backup (`xtrabackup` or `mysqldump --single-transaction --source-data=2`) + continuous binlog shipping to object storage (S3/OSS) for Point-in-Time Recovery (PITR), with weekly automated restore drills.

## 3. Local One-Command Deployment (Docker Compose)

```bash
./ops/init-env.sh              # Generate cryptographically random .env secrets
mvn -B clean package           # Build & run unit/integration tests
docker compose build app-1     # Build Java 21 runtime image
docker compose up -d           # Launch MySQL, Redis, RabbitMQ, app-1..3, Nginx
```

Endpoints:
- API Gateway (3 replicas): `http://localhost:8080`
- Single-Instance Comparison Port (`app-1` only): `http://localhost:8081`
- Swagger UI / OpenAPI: `http://localhost:8080/swagger-ui.html`, `http://localhost:8080/v3/api-docs`
- Prometheus Metrics: `http://localhost:8080/actuator/prometheus`
- RabbitMQ Management: `http://127.0.0.1:15672`
