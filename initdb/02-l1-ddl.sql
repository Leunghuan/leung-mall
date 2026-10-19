-- ============================================================================
-- L1 改造 DDL：Kafka 异步下单（第 2 周）
--
-- 执行顺序：先跑第 0 节的前置检查，确认没有重复数据，再执行第 1~4 节。
--
-- 三处 ALTER 都写成幂等（查 INFORMATION_SCHEMA 再 PREPARE 执行），重复跑不会报错 ——
-- MySQL 8 没有 ADD COLUMN / ADD INDEX IF NOT EXISTS，那是 MariaDB 的语法。
--
-- 三处与原改造方案不同（照抄原方案会报错）：
--   ① 原方案要 ADD COLUMN status —— 表里已经有 status
--      （tinyint NOT NULL DEFAULT 1，语义：1未支付 2已支付 3已核销 4已取消 5退款中 6已退款）
--   ② 原方案要 ADD COLUMN pay_time —— 表里也已经有
--   ③ 原方案用 status 0=待支付/1=已支付/2=已取消，与已有语义冲突。
--      本脚本沿用表里已有语义：1=未支付，4=已取消。
-- ============================================================================

-- ---------------------------------------------------------------- 0. 前置检查
-- 加唯一索引前必须先确认没有重复数据，否则 ALTER 会直接失败（1062）
SELECT user_id, voucher_id, COUNT(*) AS cnt
FROM tb_voucher_order
GROUP BY user_id, voucher_id
HAVING cnt > 1;
-- 期望：Empty set。若有结果，先人工确认保留哪一条（这些正是"一人多单"的历史脏数据）

-- 顺带确认 id 是不是自增
SHOW CREATE TABLE tb_voucher_order;

-- ---------------------------------------------------------------- 1. 一人一单的最终约束
-- v1 缺失的最关键约束：Kafka 是 at-least-once，重复消费必然发生，
-- 唯一索引是最后一道闸门（应用层的 count() 查询只是"乐观判断"）
SET @exists := (SELECT COUNT(*) FROM INFORMATION_SCHEMA.STATISTICS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'tb_voucher_order'
                  AND INDEX_NAME = 'uk_user_voucher');
SET @ddl := IF(@exists = 0,
    'ALTER TABLE tb_voucher_order ADD UNIQUE KEY uk_user_voucher (user_id, voucher_id)',
    'SELECT ''skip: uk_user_voucher already exists'' AS skipped');
PREPARE s FROM @ddl; EXECUTE s; DEALLOCATE PREPARE s;

-- ---------------------------------------------------------------- 2. 幂等消费表
CREATE TABLE IF NOT EXISTS tb_mq_consume_log (
    id           BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
    msg_id       VARCHAR(64)     NOT NULL COMMENT '消息唯一键（用 orderId）',
    topic        VARCHAR(64)     NOT NULL COMMENT '来源 Topic',
    consume_time DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '消费时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_msg_id (msg_id)
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '消息幂等表';

-- ---------------------------------------------------------------- 3. 死信表
CREATE TABLE IF NOT EXISTS tb_mq_dead_letter (
    id          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
    msg_id      VARCHAR(64)     NOT NULL COMMENT '消息唯一键',
    topic       VARCHAR(64)     NOT NULL COMMENT '原始 Topic',
    payload     TEXT            NULL     COMMENT '原始消息体',
    error_msg   VARCHAR(1024)   NULL     COMMENT '失败原因',
    retry_count INT             NOT NULL DEFAULT 0 COMMENT '已重试次数',
    status      TINYINT         NOT NULL DEFAULT 0 COMMENT '0待处理 1已重投 2已忽略',
    create_time DATETIME        NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '入库时间',
    PRIMARY KEY (id),
    KEY idx_status_create (status, create_time)
) ENGINE = InnoDB CHARACTER SET = utf8mb4 COLLATE = utf8mb4_general_ci COMMENT = '死信消息表';

-- ---------------------------------------------------------------- 4. 超时取消所需的支撑
-- cancel_time 表里确实没有（pay_time / use_time / refund_time 都有，唯独缺这个）
SET @exists := (SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'tb_voucher_order'
                  AND COLUMN_NAME = 'cancel_time');
SET @ddl := IF(@exists = 0,
    'ALTER TABLE tb_voucher_order ADD COLUMN cancel_time timestamp NULL DEFAULT NULL COMMENT ''取消时间'' AFTER refund_time',
    'SELECT ''skip: cancel_time already exists'' AS skipped');
PREPARE s FROM @ddl; EXECUTE s; DEALLOCATE PREPARE s;

-- 超时扫表靠这个索引：WHERE status = 1 AND create_time < ?
SET @exists := (SELECT COUNT(*) FROM INFORMATION_SCHEMA.STATISTICS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'tb_voucher_order'
                  AND INDEX_NAME = 'idx_status_create');
SET @ddl := IF(@exists = 0,
    'ALTER TABLE tb_voucher_order ADD KEY idx_status_create (status, create_time)',
    'SELECT ''skip: idx_status_create already exists'' AS skipped');
PREPARE s FROM @ddl; EXECUTE s; DEALLOCATE PREPARE s;

-- ---------------------------------------------------------------- 5. 验收
SHOW INDEX FROM tb_voucher_order;
-- 期望看到：PRIMARY, uk_user_voucher, idx_status_create

SELECT COUNT(*) FROM tb_mq_consume_log;
SELECT COUNT(*) FROM tb_mq_dead_letter;

-- ============================================================================
-- 回滚（万一唯一索引导致插入失败时用）
-- 这几条是低频手工操作，没做幂等
-- ============================================================================
-- ALTER TABLE tb_voucher_order DROP INDEX uk_user_voucher;
-- ALTER TABLE tb_voucher_order DROP INDEX idx_status_create;
-- ALTER TABLE tb_voucher_order DROP COLUMN cancel_time;
-- DROP TABLE IF EXISTS tb_mq_consume_log;
-- DROP TABLE IF EXISTS tb_mq_dead_letter;
