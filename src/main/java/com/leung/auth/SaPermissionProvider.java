package com.leung.auth;

import cn.dev33.satoken.stp.StpInterface;
import org.springframework.stereotype.Component;

import java.util.List;

/** 当接口需要校验角色或权限时，Sa-Token 会调用此提供器。 */
@Component
public class SaPermissionProvider implements StpInterface {
    private final RbacRepository repository;

    public SaPermissionProvider(RbacRepository repository) {
        this.repository = repository;
    }

    @Override
    public List<String> getPermissionList(Object loginId, String loginType) {
        return repository.permissions(Long.parseLong(loginId.toString()));
    }

    @Override
    public List<String> getRoleList(Object loginId, String loginType) {
        return repository.roles(Long.parseLong(loginId.toString()));
    }
}
