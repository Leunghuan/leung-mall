-- 已有库的阶段四增量权限：不重新绑定店铺，不给普通用户授予商家权限。
INSERT INTO tb_permission(permission_code,permission_name) VALUES('voucher:redeem','核销绑定店铺订单')
ON DUPLICATE KEY UPDATE permission_name=VALUES(permission_name);
INSERT INTO tb_role_permission(role_code,permission_code) VALUES('ADMIN','voucher:redeem'),('MERCHANT','voucher:redeem')
ON DUPLICATE KEY UPDATE permission_code=VALUES(permission_code);
