package com.leung.mapper;

import com.leung.entity.User;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;

public interface UserMapper extends BaseMapper<User> {

    /** 显式初始化管理员时幂等创建账号，不覆盖现有用户资料。 */
    @org.apache.ibatis.annotations.Insert("INSERT INTO tb_user (phone, nick_name) VALUES (#{phone}, '平台管理员') "
            + "ON DUPLICATE KEY UPDATE phone = phone")
    int ensureBootstrapUser(@org.apache.ibatis.annotations.Param("phone") String phone);

}
