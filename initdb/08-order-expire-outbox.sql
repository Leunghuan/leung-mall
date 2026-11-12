-- 阶段三第二步：准备固定支付截止时间与本地事件表，不投递消息、不执行关单。
-- 在已选择的业务数据库执行；先迁移，再启动包含 expireAt 字段的新版应用。
-- MySQL DDL 会隐式提交，本脚本不是一个可整体回滚的事务；请勿并发执行迁移。

-- 原 create_time 是 TIMESTAMP，会随会话时区显示；expire_at 使用 DATETIME。
-- 回填时固定为项目约定的上海时间，避免用 UTC 读取 create_time 后写出相差八小时的值。
SET @stage3_previous_time_zone = @@SESSION.time_zone;
SET SESSION time_zone = '+08:00';

-- 扩展期允许 NULL，兼容尚未升级的旧写入方；新版建单会显式填写，后续切换前检查空值。
-- MySQL 不支持 ADD COLUMN IF NOT EXISTS，沿用项目的信息模式检查与 PREPARE 写法。
SET @stage3_has_expire = (SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema = DATABASE() AND table_name = 'tb_voucher_order' AND column_name = 'expire_at');
SET @stage3_ddl = IF(@stage3_has_expire = 0,
    'ALTER TABLE tb_voucher_order ADD COLUMN expire_at DATETIME NULL COMMENT ''固定支付截止时间，上海时间，创建时起算十五分钟，重试不重置'' AFTER create_time',
    'SELECT ''skip: expire_at already exists'' AS migration_info');
PREPARE stage3_stmt FROM @stage3_ddl;
EXECUTE stage3_stmt;
DEALLOCATE PREPARE stage3_stmt;

-- 只补空值，重复执行不延长既有截止时间；已支付/已取消的历史状态均保持原样。
-- 显式令 update_time 等于自身，抑制该列 ON UPDATE，避免迁移改写历史业务更新时间。
UPDATE tb_voucher_order
SET expire_at = DATE_ADD(create_time, INTERVAL 15 MINUTE), update_time = update_time
WHERE expire_at IS NULL;

-- 为后续 WHERE status=1 AND expire_at<=NOW()，按 expire_at、id 游标扫描准备索引。
-- 原 idx_status_create 保留，当前每分钟旧扫描任务仍按原规则执行。
SET @stage3_has_index = (SELECT COUNT(*) FROM information_schema.statistics
    WHERE table_schema = DATABASE() AND table_name = 'tb_voucher_order' AND index_name = 'idx_status_expire_id');
SET @stage3_ddl = IF(@stage3_has_index = 0,
    'ALTER TABLE tb_voucher_order ADD INDEX idx_status_expire_id (status, expire_at, id)',
    'SELECT ''skip: idx_status_expire_id already exists'' AS migration_info');
PREPARE stage3_stmt FROM @stage3_ddl;
EXECUTE stage3_stmt;
DEALLOCATE PREPARE stage3_stmt;

-- Outbox 是与业务事务一起保存的待办事件，不是 RocketMQ 自己的消息存储表。
-- 本步仅建表，后续才实现业务事务写入、领取租约、投递、重试和失败管理。
CREATE TABLE IF NOT EXISTS tb_order_outbox (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '任务主键，用于分页与更新，不使用消息中间件生成的ID',
    event_id VARCHAR(64) NOT NULL COMMENT '稳定唯一事件号，发送重试必须沿用',
    event_type VARCHAR(32) NOT NULL COMMENT 'ORDER_TIMEOUT_CHECK或REDIS_STOCK_RELEASE',
    order_id BIGINT NOT NULL COMMENT '事件所属订单号',
    payload TEXT NOT NULL COMMENT '事件JSON正文，具体结构在业务接入时约定，订单号避免经浮点数传递',
    deliver_at DATETIME NULL COMMENT '定时检查的固定目标时刻，库存归还任务可为空',
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING待处理/PROCESSING处理中/SUCCEEDED成功/FAILED待人工处理',
    attempts INT UNSIGNED NOT NULL DEFAULT 0 COMMENT '处理尝试次数，后续领取时递增',
    next_retry_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '最早可领取时刻，与消息目标投递时刻不同',
    lease_owner VARCHAR(64) NULL COMMENT '每次领取的唯一凭证，后续更新需校验，不能只用固定实例名',
    lease_until DATETIME NULL COMMENT '处理租约截止时间，超时可重新领取，不会改变deliver_at',
    last_error VARCHAR(1000) NULL COMMENT '最近失败摘要，不写密码和token',
    completed_at DATETIME NULL COMMENT '发送确认或库存归还处理成功的时间，不代表订单已经关单',
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '事件入库时间，上海时间',
    update_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '事件记录最近更新时间',
    PRIMARY KEY (id),
    UNIQUE KEY uk_outbox_event (event_id),
    -- 当前业务每订单每类型最多一个事件；取消与退款互斥，库存最多归还一次。
    UNIQUE KEY uk_outbox_order_type (order_id, event_type),
    KEY idx_outbox_retry (status, next_retry_at, id),
    KEY idx_outbox_lease (status, lease_until, id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='订单本地事件待办表，支持可靠投递和库存补偿';

SET SESSION time_zone = @stage3_previous_time_zone;
