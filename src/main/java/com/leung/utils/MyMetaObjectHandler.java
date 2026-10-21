package com.leung.utils;

import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import org.apache.ibatis.reflection.MetaObject;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

//MyBatisPlus自动填充 1.实体字段加@TableField(fill = FieldFill.INSERT) 2. Handler  @Component（Spring 容器管理）
@Component
public class MyMetaObjectHandler implements MetaObjectHandler {
    @Override
    public void insertFill(MetaObject metaObject) {
        LocalDateTime now = LocalDateTime.now();
        strictInsertFill(metaObject, "createTime", LocalDateTime.class, now);
        // MySQL 8 中 update_time 不允许为空（explicit_defaults_for_timestamp=ON），
        // 且 strictUpdateFill 只在 UPDATE 时执行。不补这一行，INSERT 会绑定空值并触发 1048 错误。
        strictInsertFill(metaObject, "updateTime", LocalDateTime.class, now);
    }
    @Override
    public void updateFill(MetaObject metaObject) {
        strictUpdateFill(metaObject, "updateTime", LocalDateTime.class, LocalDateTime.now());
    }
}
