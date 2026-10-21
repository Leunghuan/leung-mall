package com.leung.service.impl;

import cn.dev33.satoken.stp.StpUtil;
import com.leung.auth.RbacRepository;
import cn.hutool.core.util.RandomUtil;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.leung.dto.LoginFormDTO;
import com.leung.dto.Result;
import com.leung.entity.User;
import com.leung.mapper.UserMapper;
import com.leung.service.IUserService;
import com.leung.utils.RedisConstants;
import com.leung.utils.RegexUtils;
import com.leung.utils.UserHolder;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.BitFieldSubCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import javax.annotation.Resource;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Collections;
import java.util.concurrent.TimeUnit;

import static com.leung.utils.SystemConstants.USER_NICK_NAME_PREFIX;

/**
 * <p>
 * 服务实现类
 * </p>
 *
 */
@Slf4j
@Service
public class UserServiceImpl extends ServiceImpl<UserMapper, User> implements IUserService {

    @Resource
    private StringRedisTemplate stringRedisTemplate;
    @Resource
    private RbacRepository rbacRepository;
    @Value("${leung.auth.log-verification-code:false}")
    private boolean logVerificationCode;

    private static final DefaultRedisScript<Long> VERIFY_CODE = new DefaultRedisScript<>();
    static {
        VERIFY_CODE.setLocation(new ClassPathResource("verify_code.lua"));
        VERIFY_CODE.setResultType(Long.class);
    }
    /**
     * 发送手机验证码
     */
    @Override
    public Result sendCode(String phone) {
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
        // 现有短信适配器只是开发环境桩实现，默认绝不记录验证码。
        if (logVerificationCode) {
            log.info("[仅限开发演示] 验证码：{}", code);
        }
        return Result.ok("发送成功");
    }
    /**
     * 登录功能
     * @param loginForm 登录参数，包含手机号、验证码；或者手机号、密码
     */
    @Override
    public Result login(LoginFormDTO loginForm) {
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
        // 原子完成校验和消费，避免并发登录重复使用同一个验证码。
        Long verified = stringRedisTemplate.execute(VERIFY_CODE,
                Collections.singletonList(RedisConstants.LOGIN_CODE_KEY + phone), code);
        if (!Long.valueOf(1).equals(verified)) {
            return Result.fail("验证码错误或已过期");
        }
        //查询用户是否存在
        User user = query().eq("phone", phone).one();
        if(user==null){ //不存在则创建用户并保存
            try {
                user = createUserWithPhone(phone);
            } catch (DuplicateKeyException concurrentRegistration) {
                user = query().eq("phone", phone).one();
                if (user == null) {
                    throw concurrentRegistration;
                }
            }
        }
        rbacRepository.ensureUserRole(user.getId());
        StpUtil.login(user.getId());
        return Result.ok(StpUtil.getTokenValue());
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
