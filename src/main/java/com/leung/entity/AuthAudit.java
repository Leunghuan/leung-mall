package com.leung.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/** 权限管理审计记录，与角色或店铺绑定修改在同一事务中提交。 */
@Data
@TableName("tb_auth_audit")
public class AuthAudit {
    @TableId(type = IdType.AUTO)
    private Long id;
    private Long operatorId;
    private Long targetUserId;
    private String action;
    private String detail;
}
