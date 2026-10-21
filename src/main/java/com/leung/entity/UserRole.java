package com.leung.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/** 用户角色关系使用联合主键，通过条件操作，不使用单主键方法。 */
@Data
@TableName("tb_user_role")
public class UserRole {
    private Long userId;
    private String roleCode;
}
