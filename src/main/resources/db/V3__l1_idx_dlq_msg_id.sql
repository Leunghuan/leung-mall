-- 死信表加 msg_id 索引：人工排查最常见的问法是"这条消息为什么失败"，没索引就是全表扫。
-- 不加唯一索引：这张表是 append-only 的排查表，人工重投再失败也要能写进来。
--
-- 幂等：索引已存在就跳过（MySQL 8 没有 ADD INDEX IF NOT EXISTS，那是 MariaDB 的语法）
SET @exists := (SELECT COUNT(*) FROM INFORMATION_SCHEMA.STATISTICS
                WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'tb_mq_dead_letter'
                  AND INDEX_NAME = 'idx_msg_id');
SET @ddl := IF(@exists = 0,
    'ALTER TABLE tb_mq_dead_letter ADD KEY idx_msg_id (msg_id)',
    'SELECT ''skip: idx_msg_id already exists'' AS skipped');
PREPARE s FROM @ddl; EXECUTE s; DEALLOCATE PREPARE s;

-- 验收：应看到 PRIMARY、idx_status_create、idx_msg_id
SHOW INDEX FROM tb_mq_dead_letter;
