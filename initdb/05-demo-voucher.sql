-- 演示数据：一张"现在就能买"的秒杀券。
--
-- 为什么需要它：基础 schema 里 tb_seckill_voucher 是空表，tb_voucher 里唯一那张券
-- 的活动时间停在 2022 年。不补这一条，交付后点秒杀只会得到"优惠券不存在"或"秒杀已经结束"。
--
-- 时间用"相对现在"算，避免写死日期过期；库存 100，应用启动时 SeckillStockService
-- 会把它预热到 Redis（已存在的 key 不覆盖）。

INSERT INTO tb_voucher (id, shop_id, title, sub_title, rules, pay_value, actual_value, type, status)
VALUES (100, 1, '秒杀演示券', '交付即可用', '演示数据：有效期一年', 100, 200, 1, 1)
ON DUPLICATE KEY UPDATE title = VALUES(title), status = VALUES(status);

INSERT INTO tb_seckill_voucher (voucher_id, stock, begin_time, end_time)
VALUES (100, 100, DATE_SUB(NOW(), INTERVAL 1 DAY), DATE_ADD(NOW(), INTERVAL 365 DAY))
ON DUPLICATE KEY UPDATE stock = VALUES(stock),
                        begin_time = VALUES(begin_time),
                        end_time = VALUES(end_time);
