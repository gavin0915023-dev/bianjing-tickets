# Scenic Ticketing Distributed Transaction System

Commercial-grade, horizontally scalable high-concurrency scenic ticketing transaction system built on **Java 21**, **Spring Boot 3.4**, **MySQL 8.4**, **Redis 7.4**, **RabbitMQ 3.13**, **Nginx 1.27**, and **Docker Compose**.

## Quick Start

```bash
# 1. Generate cryptographically random secrets into .env
./ops/init-env.sh

# 2. Build & run automated unit + integration + security tests
mvn -B clean package

# 3. Build Docker runtime image and launch full 7-container cluster (3 app replicas)
docker compose build app-1
docker compose up -d

# 4. Verify health & 3-replica load balancing
curl -i http://localhost:8080/api/v1/spots
```

## Key Deliverables & Documentation

- Architecture & invariants: `docs/ARCHITECTURE.md`
- Database schema & indexing: `docs/DATABASE_DESIGN.md`
- Live exported OpenAPI 3.0 spec: `docs/OPENAPI.json` (interactive Swagger UI at `http://localhost:8080/swagger-ui.html`)
- Performance test raw outputs & report: `perf/results/`, `docs/PERFORMANCE_REPORT.md`
- Fault injection scripts & report: `ops/fault/run_fault_tests.py`, `docs/FAULT_INJECTION_REPORT.md`
- Security audit & CVE check report: `ops/security/run_security_checks.py`, `docs/SECURITY_REPORT.md`
- Database backup & restore scripts: `ops/backup/backup.sh`, `ops/backup/restore.sh`
- Known issues & tech debt: `docs/KNOWN_ISSUES_AND_TECH_DEBT.md`
- Production deployment recommendations: `docs/PRODUCTION_DEPLOYMENT.md`
- Final acceptance report: `docs/FINAL_ACCEPTANCE_REPORT.md`
