package com.hmdp.service.impl;

import cn.hutool.core.bean.BeanUtil;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.hmdp.dto.Result;
import com.hmdp.dto.UserDTO;
import com.hmdp.entity.Follow;
import com.hmdp.mapper.FollowMapper;
import com.hmdp.service.IFollowService;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.service.IUserService;
import com.hmdp.utils.RedisConstants;
import com.hmdp.utils.UserHolder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * <p>
 *  服务实现类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Service
public class FollowServiceImpl extends ServiceImpl<FollowMapper, Follow> implements IFollowService {
    @Resource
    private StringRedisTemplate stringRedisTemplate;
    @Resource
    private IUserService userService;


    @Override
    public Result follow(Long followUserID, Boolean isFollow) {
        Long userId = UserHolder.getUser().getId();
        //不能关注自己
        if (userId.equals(followUserID)){
            return Result.fail("不能关注自己");
        }
        //判断是否关注
        if (isFollow){
            //关注：先查一次，避免反复点击插入重复的关注记录
            Integer count = query().eq("user_id", userId).eq("follow_user_id", followUserID).count();
            if (count != null && count > 0){
                //已经关注过了，直接把 Redis 里的集合补齐（防止 Redis 与数据库不一致后无法恢复）
                stringRedisTemplate.opsForSet().add(RedisConstants.FOLLOWS+userId, followUserID.toString());
                return Result.ok();
            }
            Follow follow = Follow.builder()
                    .userId(userId)
                    .followUserId(followUserID).build();
            boolean save = save(follow);
            if (save){
                //把关注用户的id存入redis的set集合（为"共同关注"的 SINTER 做准备）
                stringRedisTemplate.opsForSet().add(RedisConstants.FOLLOWS+userId,followUserID.toString());
            }
        }
        else {
            //取关
            boolean remove = remove(new QueryWrapper<Follow>().eq("user_id", userId).eq("follow_user_id", followUserID));
            //移出set集合
            if (remove) {
                stringRedisTemplate.opsForSet().remove(RedisConstants.FOLLOWS+userId,followUserID.toString());
            }
        }
        return Result.ok();
    }

    @Override
    public Result isFollow(Long followUserID) {
        Long userId = UserHolder.getUser().getId();
        //查询是否关注
        Integer count = query().eq("user_id", userId).eq("follow_user_id", followUserID).count();
        return Result.ok(count>0);
    }

    @Override
    public Result followCommons(Long id) {
        Long userId = UserHolder.getUser().getId();
        String key1 =RedisConstants.FOLLOWS+userId;
        String key2 =RedisConstants.FOLLOWS+id;
        Set<String> intersect = stringRedisTemplate.opsForSet().intersect(key1, key2);
        if (intersect == null  || intersect.isEmpty()){
            return Result.ok(Collections.emptyList());
        }
        //解析id
        List<Long> ids = intersect.stream().map(Long::valueOf).collect(Collectors.toList());
        List<UserDTO> users = userService.listByIds(ids).stream().map(user -> BeanUtil.copyProperties(user, UserDTO.class)).collect(Collectors.toList());
        return Result.ok(users);
    }


}
