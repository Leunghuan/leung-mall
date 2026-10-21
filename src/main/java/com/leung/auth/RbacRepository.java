package com.leung.auth;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.leung.entity.UserRole;
import com.leung.entity.Shop;
import com.leung.mapper.RbacMapper;
import com.leung.mapper.ShopMapper;
import org.springframework.stereotype.Repository;
import java.util.List;
import java.util.stream.Collectors;

/** 统一封装权限查询，数据库访问交给 MyBatis-Plus Mapper。 */
@Repository
public class RbacRepository {
    private final RbacMapper mapper;
    private final ShopMapper shopMapper;

    public RbacRepository(RbacMapper mapper, ShopMapper shopMapper) {
        this.mapper = mapper;
        this.shopMapper = shopMapper;
    }

    public List<String> roles(long userId) {
        return mapper.selectList(Wrappers.<UserRole>lambdaQuery()
                .eq(UserRole::getUserId, userId).orderByAsc(UserRole::getRoleCode))
                .stream().map(UserRole::getRoleCode).collect(Collectors.toList());
    }

    public List<String> permissions(long userId) {
        return mapper.permissions(userId);
    }

    public boolean ownsShop(long userId, long shopId) {
        return mapper.countShopBinding(userId, shopId) > 0;
    }

    public boolean shopExists(long shopId) {
        return shopMapper.selectCount(Wrappers.<Shop>lambdaQuery().eq(Shop::getId, shopId)) > 0;
    }

    public void ensureUserRole(long userId) {
        mapper.ensureRole(userId, "USER");
    }
}
