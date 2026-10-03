package com.hmdp.service.impl;

import cn.hutool.core.bean.BeanUtil;

import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.hmdp.dto.Result;
import com.hmdp.dto.ScrollResult;
import com.hmdp.dto.UserDTO;
import com.hmdp.entity.Blog;
import com.hmdp.entity.Follow;
import com.hmdp.entity.User;
import com.hmdp.mapper.BlogMapper;
import com.hmdp.service.IBlogService;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.service.IFollowService;
import com.hmdp.service.IUserService;

import com.hmdp.utils.RedisConstants;
import com.hmdp.utils.SystemConstants;
import com.hmdp.utils.UserHolder;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;


import static com.hmdp.utils.RedisConstants.BLOG_LIKED_KEY;

/**
 * <p>
 *  服务实现类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Service
public class BlogServiceImpl extends ServiceImpl<BlogMapper, Blog> implements IBlogService {

    @Resource
    private IUserService userService;
    @Resource
    private StringRedisTemplate stringRedisTemplate;
    @Resource
    private IFollowService followService;

    @Override
    public Result queryHotBlog(Integer current) {
        // 根据用户查询
        Page<Blog> page = query()
                .orderByDesc("liked")
                .page(new Page<>(current, SystemConstants.MAX_PAGE_SIZE));
        // 获取当前页数据
        List<Blog> records = page.getRecords();
        // 批量查询笔记作者（一次 IN，避免 N+1）
        fillBlogUsers(records);
        records.forEach(this::isLike);
        return Result.ok(records);
    }

    @Override
    public Result queryBlogById(Long id) {
        //查询Blog
        Blog blog = getById(id);
        if (blog==null){
            return Result.fail("笔记不存在");
        }
        //查询Blog有关用户
        queryBlogUser(blog);
        //查询Blog是否被点赞
        isLike(blog);
        return Result.ok(blog);
    }

    @Override
    public Result likeBlog(Long id) {
        //判断登录用户是否点赞
        Long userId = UserHolder.getUser().getId();
        String key = BLOG_LIKED_KEY+id;
        Double score = stringRedisTemplate.opsForZSet().score(key, userId.toString());
        if (score == null){
            boolean isSuccess = update().setSql("liked = liked + 1").eq("id", id).update();
            //保存到redis中
            if (isSuccess) {
                stringRedisTemplate.opsForZSet().add(key, String.valueOf(userId),System.currentTimeMillis());
            }
        }else{
            //已经点赞则取消点赞 数据库-1
            boolean isSuccess = update().setSql("liked = liked - 1").eq("id", id).update();
            //移除redis缓存
            if (isSuccess){
                stringRedisTemplate.opsForZSet().remove(key, String.valueOf(userId));
            }
        }
        return Result.ok();
    }

    @Override
    public Result queryBlogLikes(Long id) {
        String key = BLOG_LIKED_KEY+id;
        //查询top5点赞用户
        Set<String> top5 = stringRedisTemplate.opsForZSet().range(key, 0, 4);
        if (top5 == null || top5.isEmpty()){
            return Result.ok(Collections.emptyList());
        }
        //解析用户id 根据id查询用户
        List<Long> ids = top5.stream().map(Long::valueOf).collect(Collectors.toList());
        String idStr = StrUtil.join(",", ids);
        List<UserDTO> userDTOs = userService.query()
                .in("id",ids).last("order by field(id,"+idStr+")").list()
                .stream().map(user -> BeanUtil.copyProperties(user, UserDTO.class)).collect(Collectors.toList());
        return Result.ok(userDTOs);
    }

    @Override
    public Result saveBlog(Blog blog) {
        // 获取登录用户
        UserDTO user = UserHolder.getUser();
        blog.setUserId(user.getId());
        // 保存探店博文
        boolean save = save(blog);
        if (!save){
            return Result.fail("新增笔记失败");
        }
        //查询笔记作者的所有粉丝
        List<Follow> follows = followService.query().eq("follow_user_id", user.getId()).list();
        //推送新笔记给粉丝（推模式：写扩散，读的时候 O(1)）
        long currentTimeMillis = System.currentTimeMillis();
        //同一次推送里所有粉丝用的时间戳相同，正好保证"同一条笔记在不同粉丝收件箱里的排序位置一致"
        for (Follow follow:follows){
            Long userId = follow.getUserId();
            //自己的笔记不推给自己：查的是"关注我的人"，其中可能包含我自己的关注关系
            if (userId.equals(user.getId())){
                continue;
            }
            String key = RedisConstants.FEED_KEY+userId;
            stringRedisTemplate.opsForZSet().add(key,blog.getId().toString(),currentTimeMillis);
            //收件箱只保留最新的 N 条，否则粉丝越多、时间越久，这个 ZSet 会无限膨胀
            stringRedisTemplate.opsForZSet().removeRange(key, 0, -(RedisConstants.FEED_MAX_SIZE + 1));
        }
        // 返回id
        return Result.ok(blog.getId());
    }

    @Override
    public Result queryBlogOfFollow(Long max, Integer offset) {
        Long userId = UserHolder.getUser().getId();
        //查询收件箱  滚动分页查询
        String key = RedisConstants.FEED_KEY+userId;
        Set<ZSetOperations.TypedTuple<String>> typedTuples = stringRedisTemplate.opsForZSet()
                .reverseRangeByScoreWithScores(key, 0, max, offset, 2);
        //判断是否为空
        if (typedTuples == null || typedTuples.isEmpty()){
            return Result.ok();
        }
        //解析数据
        List<Long> ids = new ArrayList<>(typedTuples.size());
        long minTime = 0;
        int os = 1;
        for (ZSetOperations.TypedTuple<String> tuple : typedTuples){
            //获取id和时间戳
            ids.add(Long.valueOf(Objects.requireNonNull(tuple.getValue())));
            long time = Objects.requireNonNull(tuple.getScore()).longValue();
            if (time == minTime){
                os++;
            }else {
                minTime = time;
                os = 1;
            }
        }
        //根据id查询blog 封装返回
        String idStr = StrUtil.join(",", ids);
        List<Blog> blogs = query()
                .in("id",ids).last("order by field(id,"+idStr+")").list();
        //批量补全作者信息：一次 IN 查询搞定，避免"每条笔记查一次用户"的 N+1
        fillBlogUsers(blogs);
        for (Blog blog : blogs){
            //查询Blog是否被点赞
            isLike(blog);
        }
        return Result.ok(ScrollResult.builder().offset(os).minTime(minTime).list(blogs).build());
    }

    private void queryBlogUser(Blog blog) {
        if (blog == null){
            return;
        }
        fillBlogUsers(Collections.singletonList(blog));
    }

    /**
     * 批量填充笔记的作者昵称与头像：先收集去重后的 userId，一次查询，再回填
     */
    private void fillBlogUsers(List<Blog> blogs) {
        if (blogs == null || blogs.isEmpty()){
            return;
        }
        Set<Long> userIds = blogs.stream().map(Blog::getUserId).filter(Objects::nonNull).collect(Collectors.toSet());
        if (userIds.isEmpty()){
            return;
        }
        Map<Long, User> userMap = userService.listByIds(userIds).stream()
                .collect(Collectors.toMap(User::getId, user -> user));
        for (Blog blog : blogs){
            User user = userMap.get(blog.getUserId());
            if (user != null){
                blog.setName(user.getNickName());
                blog.setIcon(user.getIcon());
            }
        }
    }

    private void isLike(Blog blog) {
        UserDTO user = UserHolder.getUser();
        if (user == null){
            //用户未登录则无需查询是否点过赞
            return;
        }
        //判断用户是否点过赞
        Long userId = user.getId();
        String key = BLOG_LIKED_KEY+blog.getId();
        Double score = stringRedisTemplate.opsForZSet().score(key, userId.toString());
        blog.setIsLike(score != null);
    }

}
