-- V2__seed_reference_catalog.sql
-- Seed reference scenic spots, ticket types, dynamic pricing rules, and multi-date/multi-slot sessions.

INSERT INTO scenic_spots (id, code, name, city, address, description, daily_capacity, status) VALUES
(1, 'SPOT_PALACE', '故宫博物院', '北京', '北京市东城区景山前街4号', '中国明清两代皇家宫殿建筑群，分时段实名预约入园', 40000, 'ACTIVE'),
(2, 'SPOT_WESTLAKE', '西湖灵隐飞来峰景区', '杭州', '浙江省杭州市西湖区灵隐路法云弄1号', '江南山水与佛教石窟艺术景区', 30000, 'ACTIVE'),
(3, 'SPOT_JIUZHAI', '九寨沟风景名胜区', '阿坝', '四川省阿坝藏族羌族自治州九寨沟县', '世界自然遗产，高山彩池叠瀑景区', 25000, 'ACTIVE'),
(4, 'SPOT_HUANGSHAN', '黄山风景区', '黄山', '安徽省黄山市黄山区汤口镇', '奇松怪石云海温泉地质公园', 25000, 'ACTIVE'),
(5, 'SPOT_TERRACOTTA', '秦始皇帝陵博物院', '西安', '陕西省西安市临潼区秦陵北路', '世界文化遗产兵马俑遗址博物院', 35000, 'ACTIVE');

INSERT INTO ticket_types (id, spot_id, code, name, base_price_cents, max_per_order, refund_policy, status) VALUES
(1, 1, 'PALACE_ADULT', '成人大门票', 6000, 5, 'REFUNDABLE_BEFORE_USE', 'ACTIVE'),
(2, 1, 'PALACE_STUDENT', '学生优惠票', 3000, 5, 'REFUNDABLE_BEFORE_USE', 'ACTIVE'),
(3, 1, 'PALACE_TREASURE', '大门票+珍宝馆联票', 8000, 5, 'REFUNDABLE_BEFORE_USE', 'ACTIVE'),
(4, 2, 'WESTLAKE_ADULT', '飞来峰成人票', 4500, 5, 'REFUNDABLE_BEFORE_USE', 'ACTIVE'),
(5, 2, 'WESTLAKE_BOAT', '灵隐+西湖游船联票', 11000, 5, 'REFUNDABLE_BEFORE_USE', 'ACTIVE'),
(6, 3, 'JIUZHAI_ADULT', '九寨沟旺季门票+观光车', 28000, 5, 'REFUNDABLE_BEFORE_USE', 'ACTIVE'),
(7, 3, 'JIUZHAI_STUDENT', '九寨沟学生门票+观光车', 18500, 5, 'REFUNDABLE_BEFORE_USE', 'ACTIVE'),
(8, 4, 'HUANGSHAN_ADULT', '黄山成人全票', 19000, 5, 'REFUNDABLE_BEFORE_USE', 'ACTIVE'),
(9, 4, 'HUANGSHAN_CABLE', '黄山门票+云谷索道联票', 27000, 5, 'REFUNDABLE_BEFORE_USE', 'ACTIVE'),
(10, 5, 'TERRA_ADULT', '兵马俑成人票', 12000, 5, 'REFUNDABLE_BEFORE_USE', 'ACTIVE'),
(11, 5, 'TERRA_GUIDE', '兵马俑门票+官方讲解', 18000, 5, 'REFUNDABLE_BEFORE_USE', 'ACTIVE');

INSERT INTO pricing_rules (spot_id, ticket_type_id, rule_name, rule_type, min_occupancy_pct, multiplier_bps, fixed_price_cents, priority, active) VALUES
(NULL, NULL, '高占用率阶梯溢价(>=80%)', 'OCCUPANCY_SURGE', 80, 12000, NULL, 10, 1),
(NULL, NULL, '中高占用率阶梯溢价(>=50%)', 'OCCUPANCY_SURGE', 50, 11000, NULL, 20, 1),
(NULL, NULL, '周末动态上浮(1.10x)', 'WEEKEND_MULTIPLIER', NULL, 11000, NULL, 30, 1);

-- Generate 7 days of sessions across all 11 ticket types x 3 time slots (MORNING / AFTERNOON / EVENING)
-- Using recursive CTE in MySQL 8
INSERT INTO ticket_sessions (
    spot_id, ticket_type_id, visit_date, slot_code, start_time, end_time,
    base_price_cents, current_price_cents, total_stock, available_stock, reserved_stock, sold_stock, sale_status
)
WITH RECURSIVE day_seq(d) AS (
    SELECT 0
    UNION ALL
    SELECT d + 1 FROM day_seq WHERE d < 6
),
slots AS (
    SELECT 'MORNING_08_12' AS slot_code, '08:00:00' AS start_time, '12:00:00' AS end_time, 5000 AS default_stock
    UNION ALL
    SELECT 'AFTERNOON_12_17', '12:00:00', '17:00:00', 5000
    UNION ALL
    SELECT 'EVENING_17_21', '17:00:00', '21:00:00', 2000
)
SELECT
    tt.spot_id,
    tt.id,
    DATE_ADD(CURDATE(), INTERVAL ds.d DAY),
    s.slot_code,
    s.start_time,
    s.end_time,
    tt.base_price_cents,
    tt.base_price_cents,
    s.default_stock,
    s.default_stock,
    0,
    0,
    'ON_SALE'
FROM ticket_types tt
CROSS JOIN day_seq ds
CROSS JOIN slots s;
