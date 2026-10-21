package com.leung.auth;

import cn.dev33.satoken.exception.NotPermissionException;
import cn.dev33.satoken.stp.StpUtil;
import com.leung.config.BusinessException;
import org.springframework.stereotype.Service;

@Service
public class AccessService {
    private final RbacRepository repository;

    public AccessService(RbacRepository repository) {
        this.repository = repository;
    }

    public long userId() {
        return StpUtil.getLoginIdAsLong();
    }

    public boolean isAdmin() {
        return StpUtil.hasRole("ADMIN");
    }

    /** 权限决定能否执行操作，店铺绑定决定操作可以作用于哪些资源。 */
    public void requireShop(Long shopId, String permission) {
        if (shopId == null || shopId <= 0) {
            throw new BusinessException("店铺 ID 必须为正整数");
        }
        StpUtil.checkPermission(permission);
        if (!repository.shopExists(shopId)) {
            throw new BusinessException("店铺不存在");
        }
        if (!isAdmin() && !repository.ownsShop(userId(), shopId)) {
            throw new NotPermissionException("shop:ownership");
        }
    }
}
