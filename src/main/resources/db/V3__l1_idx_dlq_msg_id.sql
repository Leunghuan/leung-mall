-- 死信表加 msg_id 索引：人工排查最常见的问法是"这条消息为什么失败"，没索引就是全表扫。
-- 不加唯一索引：这张表是 append-only 的排查表，人工重投再失败也要能写进来。
ALTER TABLE tb_mq_dead_letter ADD KEY idx_msg_id (msg_id);

-- 验收：应看到 PRIMARY、idx_status_create、idx_msg_id
SHOW INDEX FROM tb_mq_dead_letter;
