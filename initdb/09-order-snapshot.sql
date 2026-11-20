-- 阶段四第一步：订单状态数字不变，仅扩展券核销窗口与订单快照。
-- 先迁移后启动新版；可重复执行。DDL会隐式提交，请勿并发迁移。
-- 不更新任何旧订单或券内容，不用当前券价/店名/销售时间冒充历史快照。
-- 历史券有效期保持NULL，由商家明确配置；历史订单snapshot_version为NULL。

-- 核销起点（含），上海时间；不同于秒杀销售时间
SET @stage4_has_column = (SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema=DATABASE() AND table_name='tb_voucher' AND column_name='use_begin_time');
SET @stage4_ddl = IF(@stage4_has_column=0, 'ALTER TABLE tb_voucher ADD COLUMN use_begin_time DATETIME NULL COMMENT ''核销起点（含），上海时间；不同于秒杀销售时间''', 'SELECT 1');
PREPARE stage4_stmt FROM @stage4_ddl;
EXECUTE stage4_stmt;
DEALLOCATE PREPARE stage4_stmt;

-- 核销终点（不含），历史券须人工配置后才能新建单
SET @stage4_has_column = (SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema=DATABASE() AND table_name='tb_voucher' AND column_name='use_end_time');
SET @stage4_ddl = IF(@stage4_has_column=0, 'ALTER TABLE tb_voucher ADD COLUMN use_end_time DATETIME NULL COMMENT ''核销终点（不含），历史券须人工配置后才能新建单''', 'SELECT 1');
PREPARE stage4_stmt FROM @stage4_ddl;
EXECUTE stage4_stmt;
DEALLOCATE PREPARE stage4_stmt;

-- 1为新版完整快照，历史记录不回填
SET @stage4_has_column = (SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema=DATABASE() AND table_name='tb_voucher_order' AND column_name='snapshot_version');
SET @stage4_ddl = IF(@stage4_has_column=0, 'ALTER TABLE tb_voucher_order ADD COLUMN snapshot_version INT NULL COMMENT ''1为新版完整快照，历史记录不回填''', 'SELECT 1');
PREPARE stage4_stmt FROM @stage4_ddl;
EXECUTE stage4_stmt;
DEALLOCATE PREPARE stage4_stmt;

-- 订单应付金额快照，单位分
SET @stage4_has_column = (SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema=DATABASE() AND table_name='tb_voucher_order' AND column_name='pay_amount');
SET @stage4_ddl = IF(@stage4_has_column=0, 'ALTER TABLE tb_voucher_order ADD COLUMN pay_amount BIGINT NULL COMMENT ''订单应付金额快照，单位分''', 'SELECT 1');
PREPARE stage4_stmt FROM @stage4_ddl;
EXECUTE stage4_stmt;
DEALLOCATE PREPARE stage4_stmt;

-- 抵扣面额快照，单位分
SET @stage4_has_column = (SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema=DATABASE() AND table_name='tb_voucher_order' AND column_name='voucher_value');
SET @stage4_ddl = IF(@stage4_has_column=0, 'ALTER TABLE tb_voucher_order ADD COLUMN voucher_value BIGINT NULL COMMENT ''抵扣面额快照，单位分''', 'SELECT 1');
PREPARE stage4_stmt FROM @stage4_ddl;
EXECUTE stage4_stmt;
DEALLOCATE PREPARE stage4_stmt;

-- 建单时店铺ID快照
SET @stage4_has_column = (SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema=DATABASE() AND table_name='tb_voucher_order' AND column_name='shop_id');
SET @stage4_ddl = IF(@stage4_has_column=0, 'ALTER TABLE tb_voucher_order ADD COLUMN shop_id BIGINT NULL COMMENT ''建单时店铺ID快照''', 'SELECT 1');
PREPARE stage4_stmt FROM @stage4_ddl;
EXECUTE stage4_stmt;
DEALLOCATE PREPARE stage4_stmt;

-- 建单时店铺名称快照
SET @stage4_has_column = (SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema=DATABASE() AND table_name='tb_voucher_order' AND column_name='shop_name');
SET @stage4_ddl = IF(@stage4_has_column=0, 'ALTER TABLE tb_voucher_order ADD COLUMN shop_name VARCHAR(128) NULL COMMENT ''建单时店铺名称快照''', 'SELECT 1');
PREPARE stage4_stmt FROM @stage4_ddl;
EXECUTE stage4_stmt;
DEALLOCATE PREPARE stage4_stmt;

-- 建单时券名称快照
SET @stage4_has_column = (SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema=DATABASE() AND table_name='tb_voucher_order' AND column_name='voucher_title');
SET @stage4_ddl = IF(@stage4_has_column=0, 'ALTER TABLE tb_voucher_order ADD COLUMN voucher_title VARCHAR(255) NULL COMMENT ''建单时券名称快照''', 'SELECT 1');
PREPARE stage4_stmt FROM @stage4_ddl;
EXECUTE stage4_stmt;
DEALLOCATE PREPARE stage4_stmt;

-- 建单时核销起点快照（含），上海时间
SET @stage4_has_column = (SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema=DATABASE() AND table_name='tb_voucher_order' AND column_name='use_begin_time');
SET @stage4_ddl = IF(@stage4_has_column=0, 'ALTER TABLE tb_voucher_order ADD COLUMN use_begin_time DATETIME NULL COMMENT ''建单时核销起点快照（含），上海时间''', 'SELECT 1');
PREPARE stage4_stmt FROM @stage4_ddl;
EXECUTE stage4_stmt;
DEALLOCATE PREPARE stage4_stmt;

-- 建单时核销终点快照（不含），上海时间
SET @stage4_has_column = (SELECT COUNT(*) FROM information_schema.columns
    WHERE table_schema=DATABASE() AND table_name='tb_voucher_order' AND column_name='use_end_time');
SET @stage4_ddl = IF(@stage4_has_column=0, 'ALTER TABLE tb_voucher_order ADD COLUMN use_end_time DATETIME NULL COMMENT ''建单时核销终点快照（不含），上海时间''', 'SELECT 1');
PREPARE stage4_stmt FROM @stage4_ddl;
EXECUTE stage4_stmt;
DEALLOCATE PREPARE stage4_stmt;
