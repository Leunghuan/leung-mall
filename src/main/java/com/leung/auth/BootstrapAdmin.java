package com.leung.auth;

import com.leung.utils.RegexUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.leung.entity.User;
import com.leung.mapper.UserMapper;
import com.leung.mapper.RbacMapper;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** 仅在显式配置手机号时初始化管理员，不内置账号、密码或管理员令牌。 */
@Component
public class BootstrapAdmin implements ApplicationRunner {
    private final UserMapper userMapper;
    private final RbacMapper rbacMapper;
    private final String phone;

    public BootstrapAdmin(UserMapper userMapper, RbacMapper rbacMapper,
                          @Value("${leung.auth.bootstrap-admin-phone:}") String phone) {
        this.userMapper = userMapper;
        this.rbacMapper = rbacMapper;
        this.phone = phone;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        if (phone.trim().isEmpty()) {
            return;
        }
        if (RegexUtils.isPhoneInvalid(phone)) {
            throw new IllegalArgumentException("LEUNG_BOOTSTRAP_ADMIN_PHONE 必须是合法手机号");
        }
        userMapper.ensureBootstrapUser(phone);
        Long id = userMapper.selectOne(Wrappers.<User>lambdaQuery().eq(User::getPhone, phone)).getId();
        rbacMapper.ensureRole(id, "USER");
        rbacMapper.ensureRole(id, "ADMIN");
    }
}
