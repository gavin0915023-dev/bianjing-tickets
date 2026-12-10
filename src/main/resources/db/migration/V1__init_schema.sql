-- V1__init_schema.sql
-- Commercial-grade High-Concurrency Scenic Ticketing System Schema (MySQL 8.4 InnoDB)
-- Monetary values are stored in integer minor units (cents / fen) to guarantee zero floating-point error.

CREATE TABLE users (
    id BIGINT NOT NULL AUTO_INCREMENT,
    username VARCHAR(64) NOT NULL,
    phone_hash VARCHAR(64) NULL,
    phone_encrypted VARCHAR(255) NULL,
    phone_masked VARCHAR(32) NULL,
    email VARCHAR(128) NULL,
    password_hash VARCHAR(100) NOT NULL,
    role VARCHAR(20) NOT NULL DEFAULT 'USER',
    status VARCHAR(20) NOT NULL DEFAULT 'ACTIVE',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_users_username (username),
    UNIQUE KEY uk_users_phone_hash (phone_hash),
    KEY idx_users_role_status (role, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE scenic_spots (
    id BIGINT NOT NULL AUTO_INCREMENT,
    code VARCHAR(32) NOT NULL,
    name VARCHAR(128) NOT NULL,
    city VARCHAR(64) NOT NULL,
    address VARCHAR(255) NULL,
    description TEXT NULL,
    daily_capacity INT NOT NULL DEFAULT 10000,
    status VARCHAR(20) NOT NULL DEFAULT 'ACTIVE',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_spots_code (code),
    KEY idx_spots_city_status (city, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE ticket_types (
    id BIGINT NOT NULL AUTO_INCREMENT,
    spot_id BIGINT NOT NULL,
    code VARCHAR(32) NOT NULL,
    name VARCHAR(128) NOT NULL,
    base_price_cents BIGINT NOT NULL,
    max_per_order INT NOT NULL DEFAULT 5,
    refund_policy VARCHAR(32) NOT NULL DEFAULT 'REFUNDABLE_BEFORE_USE',
    status VARCHAR(20) NOT NULL DEFAULT 'ACTIVE',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_ticket_types_code (code),
    KEY idx_ticket_types_spot (spot_id, status),
    CONSTRAINT fk_ticket_types_spot FOREIGN KEY (spot_id) REFERENCES scenic_spots (id),
    CONSTRAINT chk_ticket_type_price CHECK (base_price_cents >= 0),
    CONSTRAINT chk_ticket_type_max CHECK (max_per_order > 0 AND max_per_order <= 20)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE ticket_sessions (
    id BIGINT NOT NULL AUTO_INCREMENT,
    spot_id BIGINT NOT NULL,
    ticket_type_id BIGINT NOT NULL,
    visit_date DATE NOT NULL,
    slot_code VARCHAR(32) NOT NULL,
    start_time TIME NOT NULL,
    end_time TIME NOT NULL,
    base_price_cents BIGINT NOT NULL,
    current_price_cents BIGINT NOT NULL,
    total_stock INT NOT NULL,
    available_stock INT NOT NULL,
    reserved_stock INT NOT NULL DEFAULT 0,
    sold_stock INT NOT NULL DEFAULT 0,
    sale_status VARCHAR(20) NOT NULL DEFAULT 'ON_SALE',
    version BIGINT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_sessions_slot (spot_id, ticket_type_id, visit_date, slot_code),
    KEY idx_sessions_spot_date (spot_id, visit_date, sale_status),
    KEY idx_sessions_date_status (visit_date, sale_status),
    CONSTRAINT fk_sessions_spot FOREIGN KEY (spot_id) REFERENCES scenic_spots (id),
    CONSTRAINT fk_sessions_type FOREIGN KEY (ticket_type_id) REFERENCES ticket_types (id),
    CONSTRAINT chk_sessions_price CHECK (base_price_cents >= 0 AND current_price_cents >= 0),
    CONSTRAINT chk_sessions_stock_non_neg CHECK (total_stock >= 0 AND available_stock >= 0 AND reserved_stock >= 0 AND sold_stock >= 0),
    CONSTRAINT chk_sessions_stock_conservation CHECK (available_stock + reserved_stock + sold_stock = total_stock)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE pricing_rules (
    id BIGINT NOT NULL AUTO_INCREMENT,
    spot_id BIGINT NULL,
    ticket_type_id BIGINT NULL,
    rule_name VARCHAR(128) NOT NULL,
    rule_type VARCHAR(32) NOT NULL,
    min_occupancy_pct INT NULL,
    multiplier_bps INT NOT NULL DEFAULT 10000,
    fixed_price_cents BIGINT NULL,
    priority INT NOT NULL DEFAULT 100,
    active TINYINT(1) NOT NULL DEFAULT 1,
    effective_from DATE NULL,
    effective_to DATE NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY idx_pricing_rules_active (active, priority),
    KEY idx_pricing_rules_target (spot_id, ticket_type_id, active),
    CONSTRAINT chk_pricing_bps CHECK (multiplier_bps >= 1000 AND multiplier_bps <= 50000)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE ticket_orders (
    id BIGINT NOT NULL AUTO_INCREMENT,
    order_no VARCHAR(40) NOT NULL,
    user_id BIGINT NOT NULL,
    spot_id BIGINT NOT NULL,
    ticket_type_id BIGINT NOT NULL,
    session_id BIGINT NOT NULL,
    quantity INT NOT NULL,
    unit_price_cents BIGINT NOT NULL,
    total_amount_cents BIGINT NOT NULL,
    paid_amount_cents BIGINT NOT NULL DEFAULT 0,
    refunded_amount_cents BIGINT NOT NULL DEFAULT 0,
    status VARCHAR(24) NOT NULL,
    idempotency_key VARCHAR(64) NOT NULL,
    reservation_token VARCHAR(64) NOT NULL,
    visitor_name VARCHAR(64) NOT NULL,
    visitor_id_encrypted VARCHAR(255) NULL,
    visitor_id_masked VARCHAR(32) NULL,
    failure_reason VARCHAR(255) NULL,
    expire_at DATETIME(3) NOT NULL,
    paid_at DATETIME(3) NULL,
    cancelled_at DATETIME(3) NULL,
    refunded_at DATETIME(3) NULL,
    version BIGINT NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_orders_order_no (order_no),
    UNIQUE KEY uk_orders_user_idem (user_id, idempotency_key),
    UNIQUE KEY uk_orders_reservation_token (reservation_token),
    KEY idx_orders_user_created (user_id, created_at DESC),
    KEY idx_orders_status_expire (status, expire_at),
    KEY idx_orders_session_status (session_id, status),
    KEY idx_orders_created_at (created_at),
    CONSTRAINT chk_orders_qty CHECK (quantity > 0),
    CONSTRAINT chk_orders_amount CHECK (unit_price_cents >= 0 AND total_amount_cents = unit_price_cents * quantity),
    CONSTRAINT chk_orders_paid_refund CHECK (paid_amount_cents >= 0 AND refunded_amount_cents >= 0 AND refunded_amount_cents <= paid_amount_cents)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE stock_ledger (
    id BIGINT NOT NULL AUTO_INCREMENT,
    session_id BIGINT NOT NULL,
    order_no VARCHAR(40) NULL,
    reservation_token VARCHAR(64) NOT NULL,
    change_type VARCHAR(24) NOT NULL,
    delta_available INT NOT NULL,
    delta_reserved INT NOT NULL,
    delta_sold INT NOT NULL,
    after_available INT NOT NULL,
    after_reserved INT NOT NULL,
    after_sold INT NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_stock_ledger_token_type (reservation_token, change_type),
    KEY idx_stock_ledger_session (session_id, created_at),
    KEY idx_stock_ledger_order (order_no)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE payment_transactions (
    id BIGINT NOT NULL AUTO_INCREMENT,
    payment_no VARCHAR(40) NOT NULL,
    order_no VARCHAR(40) NOT NULL,
    user_id BIGINT NOT NULL,
    channel VARCHAR(24) NOT NULL,
    provider_trade_no VARCHAR(64) NULL,
    amount_cents BIGINT NOT NULL,
    status VARCHAR(32) NOT NULL,
    idempotency_key VARCHAR(64) NOT NULL,
    callback_payload TEXT NULL,
    callback_signature VARCHAR(128) NULL,
    paid_at DATETIME(3) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_payments_payment_no (payment_no),
    UNIQUE KEY uk_payments_provider_trade_no (provider_trade_no),
    UNIQUE KEY uk_payments_order_idem (order_no, idempotency_key),
    KEY idx_payments_order_status (order_no, status),
    KEY idx_payments_user_created (user_id, created_at DESC),
    CONSTRAINT chk_payments_amount CHECK (amount_cents > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE refund_records (
    id BIGINT NOT NULL AUTO_INCREMENT,
    refund_no VARCHAR(40) NOT NULL,
    order_no VARCHAR(40) NOT NULL,
    payment_no VARCHAR(40) NOT NULL,
    user_id BIGINT NOT NULL,
    amount_cents BIGINT NOT NULL,
    reason VARCHAR(255) NULL,
    status VARCHAR(24) NOT NULL,
    idempotency_key VARCHAR(64) NOT NULL,
    provider_refund_no VARCHAR(64) NULL,
    refunded_at DATETIME(3) NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_refunds_refund_no (refund_no),
    UNIQUE KEY uk_refunds_order_no (order_no),
    UNIQUE KEY uk_refunds_provider_no (provider_refund_no),
    UNIQUE KEY uk_refunds_order_idem (order_no, idempotency_key),
    KEY idx_refunds_user_created (user_id, created_at DESC),
    CONSTRAINT chk_refunds_amount CHECK (amount_cents > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE outbox_events (
    id BIGINT NOT NULL AUTO_INCREMENT,
    event_id VARCHAR(64) NOT NULL,
    aggregate_type VARCHAR(32) NOT NULL,
    aggregate_id VARCHAR(64) NOT NULL,
    exchange_name VARCHAR(64) NOT NULL,
    routing_key VARCHAR(64) NOT NULL,
    payload TEXT NOT NULL,
    delay_ms BIGINT NULL,
    status VARCHAR(20) NOT NULL DEFAULT 'NEW',
    retry_count INT NOT NULL DEFAULT 0,
    next_retry_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    UNIQUE KEY uk_outbox_event_id (event_id),
    KEY idx_outbox_status_retry (status, next_retry_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE reconciliation_runs (
    id BIGINT NOT NULL AUTO_INCREMENT,
    run_no VARCHAR(40) NOT NULL,
    trigger_type VARCHAR(24) NOT NULL,
    status VARCHAR(24) NOT NULL,
    sessions_checked INT NOT NULL DEFAULT 0,
    orders_checked BIGINT NOT NULL DEFAULT 0,
    issues_found INT NOT NULL DEFAULT 0,
    issues_repaired INT NOT NULL DEFAULT 0,
    summary_json TEXT NULL,
    started_at DATETIME(3) NOT NULL,
    finished_at DATETIME(3) NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_recon_run_no (run_no),
    KEY idx_recon_started (started_at DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE reconciliation_issues (
    id BIGINT NOT NULL AUTO_INCREMENT,
    run_no VARCHAR(40) NOT NULL,
    issue_type VARCHAR(48) NOT NULL,
    severity VARCHAR(16) NOT NULL,
    resource_type VARCHAR(32) NOT NULL,
    resource_id VARCHAR(64) NOT NULL,
    repaired TINYINT(1) NOT NULL DEFAULT 0,
    detail_json TEXT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY idx_recon_issues_run (run_no),
    KEY idx_recon_issues_type (issue_type, repaired)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE audit_logs (
    id BIGINT NOT NULL AUTO_INCREMENT,
    actor_user_id BIGINT NULL,
    actor_username VARCHAR(64) NULL,
    actor_role VARCHAR(20) NULL,
    action VARCHAR(64) NOT NULL,
    resource_type VARCHAR(32) NULL,
    resource_id VARCHAR(64) NULL,
    client_ip VARCHAR(64) NULL,
    request_id VARCHAR(64) NULL,
    outcome VARCHAR(20) NOT NULL,
    detail_json TEXT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id),
    KEY idx_audit_created (created_at DESC),
    KEY idx_audit_actor (actor_user_id, created_at DESC),
    KEY idx_audit_action (action, created_at DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE alert_events (
    id BIGINT NOT NULL AUTO_INCREMENT,
    alert_code VARCHAR(64) NOT NULL,
    severity VARCHAR(16) NOT NULL,
    title VARCHAR(128) NOT NULL,
    detail_json TEXT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'OPEN',
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    resolved_at DATETIME(3) NULL,
    PRIMARY KEY (id),
    KEY idx_alert_status_created (status, created_at DESC),
    KEY idx_alert_code (alert_code, created_at DESC)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
