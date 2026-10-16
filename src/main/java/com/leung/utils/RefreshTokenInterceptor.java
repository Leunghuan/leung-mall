package com.leung.utils;

import com.leung.dto.UserDTO;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.lang.Nullable;
import org.springframework.web.servlet.HandlerInterceptor;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.util.Collections;

/**
 * 登录态校验 + 续期。
 *
 * <p>原来每请求两次 Redis 往返（HGETALL 整张 Hash + EXPIRE 续期），实测占满 preHandle 耗时，
 * 而秒杀路径只用得到 id。改成 login_touch.lua 一次往返完成 HGET id + EXPIRE。
 *
 * <p>代价：UserHolder 里只有 id，nickName/icon 不再填充。需要它们的接口要自己按 id 回查
 * （见 UserController#me）。
 */
public class RefreshTokenInterceptor implements HandlerInterceptor {

    private static final DefaultRedisScript<String> LOGIN_TOUCH_SCRIPT;

    static {
        LOGIN_TOUCH_SCRIPT = new DefaultRedisScript<>();
        LOGIN_TOUCH_SCRIPT.setLocation(new ClassPathResource("login_touch.lua"));
        LOGIN_TOUCH_SCRIPT.setResultType(String.class);
    }

    private final StringRedisTemplate stringRedisTemplate;

    public RefreshTokenInterceptor(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        String token = request.getHeader("authorization");
        if (token == null) {
            return true;
        }

        // 一次往返：HGET id + EXPIRE
        String id = stringRedisTemplate.execute(
                LOGIN_TOUCH_SCRIPT,
                Collections.singletonList(RedisConstants.LOGIN_USER_KEY + token),
                String.valueOf(RedisConstants.LOGIN_USER_TTL * 60));

        if (id == null) {
            // 未登录不阻断，交给 LoginInterceptor 判
            return true;
        }

        UserDTO userDTO = new UserDTO();
        userDTO.setId(Long.valueOf(id));
        UserHolder.saveUser(userDTO);
        return HandlerInterceptor.super.preHandle(request, response, handler);
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, @Nullable Exception ex) throws Exception {
        UserHolder.removeUser();
    }
}
