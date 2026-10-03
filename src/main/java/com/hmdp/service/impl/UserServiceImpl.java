package com.hmdp.service.impl;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.util.RandomUtil;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.dto.LoginFormDTO;
import com.hmdp.dto.Result;
import com.hmdp.dto.UserDTO;
import com.hmdp.entity.User;
import com.hmdp.mapper.UserMapper;
import com.hmdp.service.IUserService;
import com.hmdp.utils.RedisConstants;
import com.hmdp.utils.RegexUtils;
import com.hmdp.utils.UserHolder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.BitFieldSubCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import javax.servlet.http.HttpSession;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.hmdp.utils.SystemConstants.USER_NICK_NAME_PREFIX;

/**
 * <p>
 * 服务实现类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
@Slf4j
@Service
public class UserServiceImpl extends ServiceImpl<UserMapper, User> implements IUserService {

    @Resource
    private StringRedisTemplate stringRedisTemplate;
    /**
     * 发送手机验证码
     */
    @Override
    public Result sendCode(String phone, HttpSession session) {
        //校验手机号是否合法
        if (RegexUtils.isPhoneInvalid(phone)) {  //不合法返回错误信息
            log.info("发送失败");
            return Result.fail("手机号格式错误");
        }
        //发送频率限制：同一个手机号 60 秒内只能发一次，防止被刷
        //setIfAbsent 是"不存在才写入"，成功说明这一分钟内还没发过
        Boolean first = stringRedisTemplate.opsForValue().setIfAbsent(
                RedisConstants.LOGIN_CODE_LIMIT_KEY + phone, "1",
                RedisConstants.LOGIN_CODE_LIMIT_TTL, TimeUnit.SECONDS);
        if (!Boolean.TRUE.equals(first)) {
            return Result.fail("验证码发送过于频繁，请稍后再试");
        }
        //合法生成验证码
        String code = RandomUtil.randomNumbers(6);
        //保存验证码到redis（TTL 与"多久内有效"一致）
        stringRedisTemplate.opsForValue().set(RedisConstants.LOGIN_CODE_KEY +phone,code,
                RedisConstants.LOGIN_CODE_TTL, TimeUnit.MINUTES);
        //发送验证码
        log.info("发送验证码成功:{}",code);
        return Result.ok("发送成功");
    }
    /**
     * 登录功能
     * @param loginForm 登录参数，包含手机号、验证码；或者手机号、密码
     */
    @Override
    public Result login(LoginFormDTO loginForm, HttpSession session) {
        //校验手机号是否合法
        String phone = loginForm.getPhone();
        if (RegexUtils.isPhoneInvalid(phone)) {  //不合法返回错误信息
            return Result.fail("手机号格式错误");
        }
        String code = loginForm.getCode();
        // 1. 优先判断验证码是否为空，防止后续空指针异常
        if (code == null || code.isEmpty()) {
            return Result.fail("验证码不能为空");
        }
        // 2. 从redis中获取保存的验证码
        String redisCode = stringRedisTemplate.opsForValue().get(RedisConstants.LOGIN_CODE_KEY + phone);
        // 3. 判断 Session 中是否有验证码（防止验证码过期或未生成）
        if (redisCode == null) {
            return Result.fail("验证码已过期，请重新获取");
        }
        // 4. 使用 .equals() 方法比较字符串的内容
        if (!redisCode.equals(code)) {
            return Result.fail("验证码错误");
        }
        // 验证通过后，立即删除 Redis 中的验证码（一次性使用）
        stringRedisTemplate.delete(RedisConstants.LOGIN_CODE_KEY + phone);
        //查询用户是否存在
        User user = query().eq("phone", phone).one();
        if(user==null){ //不存在则创建用户并保存
            user=createUserWithPhone(phone);
        }
        //保存用户信息到redis
        //生成并保存登录凭证token
        String token = UUID.randomUUID().toString();
        UserDTO userDTO = BeanUtil.copyProperties(user, UserDTO.class);
        Map<String, Object> userMap = BeanUtil.beanToMap(userDTO);
        Map<String, String> stringUserMap = new HashMap<>();
        //用 String.valueOf 之前先判空：icon 为 null 时会被存成字符串 "null"，回填后就变成昵称/头像叫 "null"
        userMap.forEach((k, v) -> stringUserMap.put(k, v == null ? "" : v.toString()));
        stringRedisTemplate.opsForHash().putAll(RedisConstants.LOGIN_USER_KEY+token,stringUserMap);
        //设置token有效期30min（滑动过期：每次请求由 RefreshTokenInterceptor 续期）
        stringRedisTemplate.expire(RedisConstants.LOGIN_USER_KEY+token,
                RedisConstants.LOGIN_USER_TTL,TimeUnit.MINUTES);
        return Result.ok(token);
    }

    @Override
    public Result sign() {
        //获取当前登录用户
        Long id = UserHolder.getUser().getId();
        //获取日期
        LocalDateTime now = LocalDateTime.now();
        //拼接key
        String keySuffix = now.format(DateTimeFormatter.ofPattern(":yyyyMM"));
        String key = RedisConstants.USER_SIGN_KEY+id+keySuffix;
        //获取今日是这个月第几天
        int dayOfMonth = now.getDayOfMonth();
        //写入redis
        stringRedisTemplate.opsForValue().setBit(key,dayOfMonth-1,true);
        return Result.ok();
    }

    @Override
    public Result signCount() {
        //获取当前登录用户
        Long id = UserHolder.getUser().getId();
        //获取日期
        LocalDateTime now = LocalDateTime.now();
        //拼接key
        String keySuffix = now.format(DateTimeFormatter.ofPattern(":yyyyMM"));
        String key = RedisConstants.USER_SIGN_KEY+id+keySuffix;
        //获取今日是这个月第几天
        int dayOfMonth = now.getDayOfMonth();
        //获取本月截至今天为止签到记录 返回十进制
        List<Long> result = stringRedisTemplate.opsForValue().bitField(key,
                BitFieldSubCommands.create()
                        .get(BitFieldSubCommands.BitFieldType.unsigned(dayOfMonth)).valueAt(0));
        if (result==null ||result.isEmpty()){
            return Result.ok(0);
        }
        Long num = result.get(0);
        if (num==null ||num==0){
            return Result.ok(0);
        }
        //遍历
        int count = 0;
        while (true){
            if ((num&1)==0){
                //做与运算得到该数字的最后一个bit位   判断这个bit是否为0
                break;
            }else {
                //不为零则说明已经签到
                count++;
            }
            //把数字右移一位 去掉最后一个bit 从下一个bit继续
            num >>>= 1;
        }
        return Result.ok(count);
    }

    private User createUserWithPhone(String phone) {
        String name = USER_NICK_NAME_PREFIX+RandomUtil.randomString(10);
        User user = User.builder().phone(phone).nickName(name).build();
        save(user);
        return user;
    }
}
