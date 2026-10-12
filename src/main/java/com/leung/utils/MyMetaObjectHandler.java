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
        // update_time is NOT NULL in MySQL 8 (explicit_defaults_for_timestamp=ON),
        // and strictUpdateFill only runs on UPDATE. Without this line every INSERT
        // binds update_time = null and fails with error 1048.
        strictInsertFill(metaObject, "updateTime", LocalDateTime.class, now);
    }
    @Override
    public void updateFill(MetaObject metaObject) {
        strictUpdateFill(metaObject, "updateTime", LocalDateTime.class, LocalDateTime.now());
    }
}
