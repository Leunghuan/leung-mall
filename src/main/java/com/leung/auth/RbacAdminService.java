package com.leung.auth;

import cn.dev33.satoken.stp.StpUtil;
import com.leung.config.BusinessException;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.leung.entity.UserRole;
import com.leung.entity.User;
import com.leung.entity.AuthAudit;
import com.leung.mapper.RbacMapper;
import com.leung.mapper.UserMapper;
import com.leung.mapper.AuthAuditMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

@Service
public class RbacAdminService {
    private final RbacMapper mapper;
    private final UserMapper userMapper;
    private final AuthAuditMapper auditMapper;
    private final AccessService access;
    private final RbacRepository repository;

    public RbacAdminService(RbacMapper mapper, UserMapper userMapper, AuthAuditMapper auditMapper,
                            AccessService access, RbacRepository repository) {
        this.mapper = mapper;
        this.userMapper = userMapper;
        this.auditMapper = auditMapper;
        this.access = access;
        this.repository = repository;
    }

    public Map<String, Object> describe(long userId) {
        StpUtil.checkPermission("admin:manage");
        requireUser(userId);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("userId", userId);
        result.put("roles", repository.roles(userId));
        result.put("permissions", repository.permissions(userId));
        result.put("shopIds", mapper.shopIds(userId));
        return result;
    }

    @Transactional
    public void changeRole(long userId, String role, boolean grant) {
        StpUtil.checkPermission("admin:manage");
        requireUser(userId);
        if (!Arrays.asList("USER", "MERCHANT", "ADMIN").contains(role)) {
            throw new BusinessException("角色只允许 USER、MERCHANT、ADMIN");
        }
        if (!grant && "USER".equals(role)) {
            throw new BusinessException("普通用户基础角色不能移除");
        }
        if (!grant && "ADMIN".equals(role) && access.userId() == userId) {
            throw new BusinessException("不能移除自己的管理员角色");
        }
        if (!grant && "ADMIN".equals(role)) {
            // 串行化管理员移除操作，并使用当前锁定读，避免读取旧的 MVCC 快照。
            mapper.lockAdminRole();
            List<Long> admins = mapper.lockAdminUsers();
            if (admins.size() == 1 && admins.contains(userId)) {
                throw new BusinessException("不能移除最后一个管理员");
            }
        }
        if (grant) {
            mapper.ensureRole(userId, role);
        } else {
            mapper.delete(Wrappers.<UserRole>lambdaQuery().eq(UserRole::getUserId, userId)
                    .eq(UserRole::getRoleCode, role));
        }
        // 权限提供器每次都从数据库读取，不需要额外清理可能过期的角色缓存。
        audit(userId, grant ? "GRANT_ROLE" : "REVOKE_ROLE", role);
    }

    @Transactional
    public void bindShop(long userId, long shopId, boolean bind) {
        StpUtil.checkPermission("admin:manage");
        requireUser(userId);
        if (!repository.shopExists(shopId)) {
            throw new BusinessException("店铺不存在");
        }
        if (bind) {
            mapper.bindShop(userId, shopId);
            mapper.ensureRole(userId, "MERCHANT");
        } else {
            mapper.unbindShop(userId, shopId);
        }
        audit(userId, bind ? "BIND_SHOP" : "UNBIND_SHOP", String.valueOf(shopId));
    }

    public void kickout(long userId) {
        StpUtil.checkPermission("admin:manage");
        requireUser(userId);
        StpUtil.kickout(userId);
        audit(userId, "KICKOUT", "all sessions");
    }

    private void requireUser(long userId) {
        if (userId <= 0 || userMapper.selectCount(Wrappers.<User>lambdaQuery().eq(User::getId, userId)) == 0) {
            throw new BusinessException("用户不存在");
        }
    }

    private void audit(long targetId, String action, String detail) {
        AuthAudit audit = new AuthAudit();
        audit.setOperatorId(access.userId());
        audit.setTargetUserId(targetId);
        audit.setAction(action);
        audit.setDetail(detail);
        auditMapper.insert(audit);
    }
}
