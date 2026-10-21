package com.leung.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.leung.entity.UserRole;
import org.apache.ibatis.annotations.*;
import java.util.List;

/** 联合主键关系的幂等写入和关联查询保留明确的 SQL。 */
public interface RbacMapper extends BaseMapper<UserRole> {
    @Select("SELECT DISTINCT rp.permission_code FROM tb_role_permission rp "
            + "JOIN tb_user_role ur ON ur.role_code = rp.role_code WHERE ur.user_id = #{userId}")
    List<String> permissions(@Param("userId") long userId);

    @Insert("INSERT INTO tb_user_role (user_id, role_code) VALUES (#{userId}, #{role}) "
            + "ON DUPLICATE KEY UPDATE role_code = role_code")
    int ensureRole(@Param("userId") long userId, @Param("role") String role);

    @Select("SELECT COUNT(*) FROM tb_user_shop WHERE user_id = #{userId} AND shop_id = #{shopId}")
    int countShopBinding(@Param("userId") long userId, @Param("shopId") long shopId);

    @Select("SELECT shop_id FROM tb_user_shop WHERE user_id = #{userId} ORDER BY shop_id")
    List<Long> shopIds(@Param("userId") long userId);

    @Insert("INSERT INTO tb_user_shop (user_id, shop_id) VALUES (#{userId}, #{shopId}) "
            + "ON DUPLICATE KEY UPDATE shop_id = shop_id")
    int bindShop(@Param("userId") long userId, @Param("shopId") long shopId);

    @Delete("DELETE FROM tb_user_shop WHERE user_id = #{userId} AND shop_id = #{shopId}")
    int unbindShop(@Param("userId") long userId, @Param("shopId") long shopId);

    /** 锁住固定角色行，使并发撤销管理员按顺序检查剩余人数。 */
    @Select("SELECT role_code FROM tb_role WHERE role_code = 'ADMIN' FOR UPDATE")
    String lockAdminRole();

    /** 当前锁定读，避免事务快照遗漏其他事务刚提交的角色变更。 */
    @Select("SELECT user_id FROM tb_user_role WHERE role_code = 'ADMIN' FOR UPDATE")
    List<Long> lockAdminUsers();
}
