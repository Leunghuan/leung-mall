-- 阶段四第二步：仅创建支付流水、退款流水和业务审计；不生成流水，不修改订单或库存。
-- MySQL 8.0.16+执行CHECK约束，当前验收环境为MySQL8.4。DDL隐式提交，请勿并发迁移。
-- 可重复执行CREATE IF NOT EXISTS，不覆盖已有记录；未来改列/约束须另写增量脚本。
-- 不使用跨表外键，沿用项目逻辑关联。订单归属、金额匹配、退款资格须后续业务事务校验。

CREATE TABLE IF NOT EXISTS tb_payment_record (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '数据库行主键，不是支付业务单号',
    pay_no VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '支付业务单号，重试及结果通知沿用',
    order_id BIGINT NOT NULL COMMENT '关联订单，多个明确失败的尝试可保留',
    user_id BIGINT NOT NULL COMMENT '支付用户，以登录身份和订单归属确认',
    shop_id BIGINT NOT NULL COMMENT '订单店铺快照，不能从当前券表重算',
    request_key VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '客户端请求幂等键，同用户范围唯一',
    channel VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'MOCK' COMMENT '本轮只规划本地模拟渠道',
    amount BIGINT NOT NULL COMMENT '本次支付金额，整数分，后续须等于订单pay_amount',
    currency CHAR(3) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'CNY' COMMENT '当前只支持人民币',
    status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/REVIEW/SUCCEEDED/FAILED/CLOSED',
    channel_trade_no VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL COMMENT '渠道交易号，尚未返回时为NULL而非空串',
    failure_code VARCHAR(64) NULL COMMENT '明确失败或关闭原因代码，不存敏感原始请求',
    last_error VARCHAR(1000) NULL COMMENT '错误摘要，不记录密码、token或完整银行卡信息',
    paid_at DATETIME NULL COMMENT '成功支付的数据库业务时间，上海时间',
    completed_at DATETIME NULL COMMENT '明确终态时间，结果未知时不得伪造完成',
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间，上海时间',
    update_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '最近更新时间',
    -- 失败/明确关闭的尝试不占位；进行中、未知结果或成功的尝试占位，防重复支付。
    blocking_order_id BIGINT GENERATED ALWAYS AS
        (CASE WHEN status IN ('PENDING','REVIEW','SUCCEEDED') THEN order_id ELSE NULL END) STORED,
    PRIMARY KEY (id),
    UNIQUE KEY uk_payment_no (pay_no),
    UNIQUE KEY uk_payment_request (user_id, request_key),
    UNIQUE KEY uk_payment_channel_trade (channel, channel_trade_no),
    UNIQUE KEY uk_payment_blocking_order (blocking_order_id),
    KEY idx_payment_order (order_id, id),
    CONSTRAINT ck_payment_amount CHECK (amount > 0),
    CONSTRAINT ck_payment_owner CHECK (order_id > 0 AND user_id > 0 AND shop_id > 0),
    CONSTRAINT ck_payment_currency CHECK (currency = 'CNY'),
    CONSTRAINT ck_payment_status CHECK (status IN ('PENDING','REVIEW','SUCCEEDED','FAILED','CLOSED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='支付业务流水，尚未接入支付动作';

CREATE TABLE IF NOT EXISTS tb_refund_record (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '数据库行主键',
    refund_no VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '退款业务单号，同次退款重试必须沿用',
    pay_no VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '原成功支付单号，后续服务核对真实支付流水',
    order_id BIGINT NOT NULL COMMENT '关联订单',
    user_id BIGINT NOT NULL COMMENT '申请用户',
    shop_id BIGINT NOT NULL COMMENT '订单店铺快照',
    request_key VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '同用户范围的退款请求幂等键',
    channel VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'MOCK' COMMENT '模拟退款渠道',
    amount BIGINT NOT NULL COMMENT '退款金额，整数分，后续首版全额退款',
    currency CHAR(3) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'CNY',
    reason VARCHAR(255) NULL COMMENT '申请原因摘要',
    status VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/PROCESSING/REVIEW/SUCCEEDED/FAILED',
    channel_refund_no VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NULL COMMENT '渠道退款号，未知时为NULL',
    attempts INT NOT NULL DEFAULT 0 COMMENT '后续任务实际领取次数，本步不运行任务',
    next_retry_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '后续任务重试时间，不是券有效期',
    lease_owner VARCHAR(64) NULL COMMENT '每次领取的新凭证，预留后续任务租约',
    lease_until DATETIME NULL COMMENT '租约截止时间，过期不等于退款失败',
    failure_code VARCHAR(64) NULL COMMENT '明确拒绝代码或待核查原因',
    last_error VARCHAR(1000) NULL COMMENT '错误摘要，禁止保存敏感认证信息',
    refunded_at DATETIME NULL COMMENT '确认退款成功时间，上海时间',
    completed_at DATETIME NULL COMMENT '确认成功或明确失败时间，未知结果不填',
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
    update_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    -- REVIEW仍占位：耗尽本地重试但结果未知时不能放开第二笔退款。
    blocking_order_id BIGINT GENERATED ALWAYS AS
        (CASE WHEN status IN ('PENDING','PROCESSING','REVIEW','SUCCEEDED') THEN order_id ELSE NULL END) STORED,
    PRIMARY KEY (id),
    UNIQUE KEY uk_refund_no (refund_no),
    UNIQUE KEY uk_refund_request (user_id, request_key),
    UNIQUE KEY uk_refund_channel_no (channel, channel_refund_no),
    UNIQUE KEY uk_refund_blocking_order (blocking_order_id),
    KEY idx_refund_order (order_id, id),
    KEY idx_refund_payment (pay_no, id),
    KEY idx_refund_retry (status, next_retry_at, id),
    KEY idx_refund_lease (status, lease_until, id),
    CONSTRAINT ck_refund_amount CHECK (amount > 0),
    CONSTRAINT ck_refund_owner CHECK (order_id > 0 AND user_id > 0 AND shop_id > 0),
    CONSTRAINT ck_refund_currency CHECK (currency = 'CNY'),
    CONSTRAINT ck_refund_attempts CHECK (attempts >= 0),
    CONSTRAINT ck_refund_status CHECK (status IN ('PENDING','PROCESSING','REVIEW','SUCCEEDED','FAILED')),
    CONSTRAINT ck_refund_lease_pair CHECK ((lease_owner IS NULL AND lease_until IS NULL) OR
        (lease_owner IS NOT NULL AND lease_until IS NOT NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='退款流水及后续持久任务基础，本步不执行退款';

CREATE TABLE IF NOT EXISTS tb_business_audit (
    id BIGINT NOT NULL AUTO_INCREMENT COMMENT '数据库行主键',
    event_id VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '一次逻辑审计事件号，重复通知不能重复记账',
    order_id BIGINT NOT NULL COMMENT '关联订单',
    biz_type VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT 'ORDER/PAYMENT/REFUND/REDEEM',
    biz_no VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT '支付单号、退款单号或其他业务标识',
    action VARCHAR(64) NOT NULL COMMENT '后续服务固定填写，如PAYMENT_SUCCEEDED，不信任客户端动作名',
    operator_type VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT 'USER/MERCHANT/ADMIN/SYSTEM',
    operator_id BIGINT NULL COMMENT '用户/商家/管理员ID，系统动作留NULL而非伪造用户0',
    result VARCHAR(16) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT 'SUCCESS/FAILURE/PENDING，表示操作结果',
    from_order_status INT NULL COMMENT '操作前订单状态，非支付/退款流水状态',
    to_order_status INT NULL COMMENT '操作后订单状态',
    detail VARCHAR(1000) NULL COMMENT '最小必要摘要，不保存原始请求、token、密码或完整银行卡信息',
    trace_id VARCHAR(64) NULL COMMENT '关联日志链路，不能代替业务幂等键',
    create_time DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '业务审计按约定追加，不自动覆盖历史行',
    PRIMARY KEY (id),
    UNIQUE KEY uk_business_audit_event (event_id),
    KEY idx_business_audit_order (order_id, id),
    KEY idx_business_audit_biz (biz_type, biz_no, id),
    CONSTRAINT ck_audit_order CHECK (order_id > 0),
    CONSTRAINT ck_audit_type CHECK (biz_type IN ('ORDER','PAYMENT','REFUND','REDEEM')),
    CONSTRAINT ck_audit_result CHECK (result IN ('SUCCESS','FAILURE','PENDING')),
    CONSTRAINT ck_audit_operator CHECK ((operator_type='SYSTEM' AND operator_id IS NULL) OR
        (operator_type IN ('USER','MERCHANT','ADMIN') AND operator_id IS NOT NULL AND operator_id > 0)),
    CONSTRAINT ck_audit_from CHECK (from_order_status IS NULL OR from_order_status IN (1,2,3,4,5,6)),
    CONSTRAINT ck_audit_to CHECK (to_order_status IS NULL OR to_order_status IN (1,2,3,4,5,6))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='交易业务审计，与权限审计分开，后续与业务动作同事务写入';
