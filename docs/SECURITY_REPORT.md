# Security Verification & Dependency Vulnerability Report

Verification Tool: `ops/security/run_security_checks.py` (live cluster execution) + JUnit 5 `TicketingSecurityAndFlowTest` & `CryptoAndJwtSecurityTest`.
Raw Evidence: `perf/results/security_audit_results.json`, `perf/results/maven_deps.txt`.

## 1. Live Application Security Verification Matrix

| # | Security Control | Verification Method | Result | Evidence |
|---|---|---|---|---|
| 1 | Unauthenticated Access & HTTP Security Headers | `GET /api/v1/orders` without JWT | **PASS** | HTTP `401`; `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY` |
| 2 | Password Storage & PII Protection | Register user + inspect response & DB design | **PASS** | BCrypt(10) hashing; `passwordHash` omitted from API; phone masked (`136****2372`) & AES-256-GCM encrypted at rest; self-register forces `role=USER` |
| 3 | Role-Based Access Control (RBAC) | Regular `USER` vs `ADMIN` on `/api/v1/admin/audit-logs` | **PASS** | `USER` -> HTTP `403`; `ADMIN` -> HTTP `200` |
| 4 | Object-Level Authorization (BOLA / IDOR) | User B calls `GET`, `cancel`, `pay`, `refund` on User A's order | **PASS** | All 4 cross-user operations blocked with HTTP `403` and logged to `audit_logs`; visitor ID masked (`110***********1234`) |
| 5 | SQL Injection & Input Validation | SQLi payloads on `/auth/login` and `/spots?city=`; negative quantity on `/orders/rush` | **PASS** | Parameterized JPA/JDBC neutralized SQLi (`401` on login, `0` rows on `city=' OR 1=1 --`); Bean Validation returned `400`; `max_per_order` enforced in service |
| 6 | Payment Callback Authenticity & Anti-Replay | Invalid HMAC, valid HMAC, identical nonce replay, stale timestamp (-9999s) | **PASS** | Bad signature -> `401 INVALID_SIGNATURE` + alert; Valid -> `200`; Replay nonce -> `409 REPLAY_DETECTED`; Stale timestamp -> `409 REPLAY_DETECTED` |
| 7 | Security Audit Logging (`REQUIRES_NEW`) | Inspect `/api/v1/admin/audit-logs` after blocked attacks | **PASS** | Recorded `ORDER_READ/CANCEL/REFUND_IDOR_BLOCKED`, `PAYMENT_INIT_IDOR_BLOCKED`, `PAYMENT_CALLBACK_INVALID_SIGNATURE`, `PAYMENT_LATE_CALLBACK_COMPENSATED`, `USER_LOGIN`, `USER_REGISTER`, admin actions |
| 8 | Distributed Redis Rate Limiting (Active During Load Tests) | 90 concurrent write requests from single user exceeding `burst=40` | **PASS** | `40` requests rejected with HTTP `429 Too Many Requests` (rate limiter kept ON during all k6 load benchmarks) |
| 9 | Hardcoded Production Secrets Scan & Startup Guard | Static regex scan over `src/main` + `AppProperties.validate()` unit test | **PASS** | `0` hardcoded secrets found; startup fails fast if `JWT_SECRET`, `DATA_ENCRYPTION_KEY`, or `PAYMENT_WEBHOOK_SECRET` missing/weak |
| 10 | Independent Audit Hardening (`X-Forwarded-For` Spoofing) | Fixed `RateLimitFilter.extractClientIp()` + Nginx `X-Real-IP`/`X-Forwarded-For` overwrite + unit test | **PASS** | Client-spoofed leftmost XFF header cannot bypass IP-scoped rate limits |

## 2. Dependency Vulnerability Audit (Google OSV.dev Batch API)

All runtime Maven dependencies (`126` JARs resolved via `mvn dependency:list -DincludeScope=runtime`) were queried live against `https://api.osv.dev/v1/querybatch`.

### Remediation Performed During Challenge
- Initial scan on Spring Boot `3.4.5` detected **~113 advisories** across `tomcat-embed-core 10.1.40`, `logback-core 1.5.18`, `spring-security-core 6.4.5`, `spring-core 6.2.6`, `spring-boot 3.4.5`, and `micrometer-core 1.14.6`.
- Upgraded parent POM to **Spring Boot `3.5.16`** -> eliminated all `spring-boot`, `spring-boot-autoconfigure`, `spring-core`, `spring-security-core`, `logback-core`, and `micrometer-core` advisories, reducing total advisories to **36**.

### Remaining Open Upstream Dependency Advisories (Honest Disclosure)
The following **36 advisories** remain in transitive dependencies pinned by the Spring Boot `3.5.16` / Springdoc `2.8.6` BOM as of 2026-12-08 and require explicit BOM overrides or migration to Spring Boot 4.x before production go-live:

| Artifact | Resolved Version | Advisory Count | Sample OSV / GHSA IDs | Recommended Production Action |
|---|---|---|---|---|
| `com.rabbitmq:amqp-client` | `5.25.0` | 10 | `GHSA-5m9f-rphj-c435`, `GHSA-5xwg-cfvj-gff5`, `GHSA-68mj-5wr7-6fgg` | Upgrade `amqp-client` / Spring AMQP to patched 5.x/6.x |
| `com.fasterxml.jackson.core:jackson-databind` | `2.21.4` | 9 | `GHSA-5gvw-p9qm-jgwh`, `GHSA-5jmj-h7xm-6q6v`, `GHSA-cxp5-3px4-pw24` | Override `jackson-bom.version` to patched release |
| `org.apache.tomcat.embed:tomcat-embed-core` | `10.1.55` | 7 | `GHSA-5v3h-fjv2-54fg`, `GHSA-9xv2-5v5q-p794`, `GHSA-f525-44xv-f2qj` | Override `tomcat.version` to latest 10.1.x / 11.x security patch |
| `org.springframework:spring-web` / `spring-webmvc` | `6.2.19` | 3 | `GHSA-549f-4rpc-3rw9`, `GHSA-j9f9-w8pj-32f8`, `GHSA-pc63-qcmh-9cmg` | Upgrade Spring Framework BOM / migrate to Spring Boot 4.x |
| `io.netty:netty-handler` / `netty-codec` | `4.1.135.Final` | 3 | `GHSA-c4c3-7fpv-j4q5`, `GHSA-fccg-mwvh-qqg4`, `GHSA-558v-64gr-wgg4` | Override `netty.version` to latest patched 4.1.x/4.2.x |
| `com.fasterxml.jackson.core:jackson-core` | `2.21.4` | 2 | `GHSA-7hhh-6rmp-j9qf`, `GHSA-p6pp-m3f8-5c89` | Covered by Jackson BOM override |
| `org.apache.commons:commons-lang3` | `3.17.0` | 1 | `GHSA-j288-q9x7-2f5v` | Pin `commons-lang3` >= 3.18.0 in `dependencyManagement` |
| `org.apache.logging.log4j:log4j-api` | `2.24.3` | 1 | `GHSA-qv9r-c865-cp47` | Override `log4j2.version` (Log4j Core is not used; Logback is active) |

## 3. Residual Security Risks Before Commercial Launch
1. **No TLS Termination in Local Compose**: Local Docker Compose serves plain HTTP on `localhost:8080`. Production MUST terminate TLS 1.3 at edge Nginx/ALB and enforce HSTS.
2. **JWT Revocation**: Stateless JWTs remain valid until expiry (`7200s`) unless a Redis JTI revocation list is checked on `JwtAuthFilter` (recommended for forced logout / compromised token invalidation).
3. **Bootstrap Admin Account**: Should be disabled after initial provisioning (remove `ADMIN_BOOTSTRAP_PASSWORD` from runtime environment and enforce MFA for admin roles).
4. **Upstream Dependency Advisories**: Apply BOM version overrides / CI SCA gate (Trivy/OSV-scanner blocking High/Critical CVEs) prior to public deployment.
