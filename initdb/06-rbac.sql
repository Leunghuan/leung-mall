-- Stage 1. Also run this file once against an EXISTING database before upgrading the app.
-- Idempotent: no business table is dropped and no existing privilege is removed.
CREATE TABLE IF NOT EXISTS tb_role (
    role_code VARCHAR(32) NOT NULL PRIMARY KEY,
    role_name VARCHAR(64) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS tb_permission (
    permission_code VARCHAR(64) NOT NULL PRIMARY KEY,
    permission_name VARCHAR(64) NOT NULL
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS tb_role_permission (
    role_code VARCHAR(32) NOT NULL,
    permission_code VARCHAR(64) NOT NULL,
    PRIMARY KEY (role_code, permission_code)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS tb_user_role (
    user_id BIGINT UNSIGNED NOT NULL,
    role_code VARCHAR(32) NOT NULL,
    PRIMARY KEY (user_id, role_code),
    KEY idx_role (role_code, user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS tb_user_shop (
    user_id BIGINT UNSIGNED NOT NULL,
    shop_id BIGINT UNSIGNED NOT NULL,
    PRIMARY KEY (user_id, shop_id),
    KEY idx_shop (shop_id, user_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS tb_uploaded_image (
    file_name VARCHAR(160) NOT NULL PRIMARY KEY,
    user_id BIGINT UNSIGNED NOT NULL,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_user (user_id, create_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE IF NOT EXISTS tb_auth_audit (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
    operator_id BIGINT UNSIGNED NOT NULL,
    target_user_id BIGINT UNSIGNED NOT NULL,
    action VARCHAR(40) NOT NULL,
    detail VARCHAR(160) NOT NULL,
    create_time TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_target (target_user_id, create_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT INTO tb_role (role_code, role_name) VALUES
('USER', '普通用户'), ('MERCHANT', '商家'), ('ADMIN', '管理员')
ON DUPLICATE KEY UPDATE role_name = VALUES(role_name);

INSERT INTO tb_permission (permission_code, permission_name) VALUES
('shop:create', '创建店铺'), ('shop:update', '修改绑定店铺'),
('voucher:create', '为绑定店铺创建券'), ('admin:manage', '后台及运维管理'),
('voucher:redeem', '核销绑定店铺订单')
ON DUPLICATE KEY UPDATE permission_name = VALUES(permission_name);

INSERT INTO tb_role_permission (role_code, permission_code) VALUES
('ADMIN', 'shop:create'), ('ADMIN', 'shop:update'),
('ADMIN', 'voucher:create'), ('ADMIN', 'admin:manage'),
('MERCHANT', 'shop:update'), ('MERCHANT', 'voucher:create'),
('ADMIN', 'voucher:redeem'), ('MERCHANT', 'voucher:redeem')
ON DUPLICATE KEY UPDATE permission_code = VALUES(permission_code);

-- Existing users get the ordinary role. Nobody automatically becomes an admin/merchant.
INSERT INTO tb_user_role (user_id, role_code)
SELECT id, 'USER' FROM tb_user
ON DUPLICATE KEY UPDATE role_code = role_code;
