-- 阶段二：只新增预占处理表，不修改已有订单状态和一人一券唯一约束。
-- 停止旧版应用后执行，再启动新版；旧版消费者不认识 REJECTED，不能混跑。
CREATE TABLE IF NOT EXISTS tb_order_reservation (
    order_id BIGINT NOT NULL COMMENT '与用户拿到的订单号一致，也是幂等键',
    user_id BIGINT NOT NULL,
    voucher_id BIGINT NOT NULL,
    reserved_at BIGINT NOT NULL COMMENT '首次预占的 Unix 毫秒，补发不重置',
    state VARCHAR(16) NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING/CREATED/REJECTED',
    reject_reason VARCHAR(255) NULL,
    next_repair_at BIGINT NOT NULL COMMENT '允许下一次对账补发的时间',
    release_status VARCHAR(16) NOT NULL DEFAULT 'NONE' COMMENT 'NONE/PENDING/DONE',
    release_retry_at BIGINT NOT NULL DEFAULT 0,
    release_attempts INT NOT NULL DEFAULT 0,
    last_error VARCHAR(255) NULL,
    PRIMARY KEY (order_id),
    KEY idx_pending_repair (state, next_repair_at, order_id),
    KEY idx_release_retry (release_status, release_retry_at, order_id),
    KEY idx_reservation_owner (user_id, order_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='秒杀预占处理终态与失败预占释放任务';
