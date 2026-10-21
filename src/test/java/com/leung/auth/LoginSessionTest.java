package com.leung.auth;

import cn.dev33.satoken.stp.StpUtil;
import com.baomidou.mybatisplus.extension.conditions.query.QueryChainWrapper;
import com.leung.dto.LoginFormDTO;
import com.leung.dto.Result;
import com.leung.entity.User;
import com.leung.service.impl.UserServiceImpl;
import org.junit.jupiter.api.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class LoginSessionTest {
    private StageOneDatabase database;
    private SaTestContext sa;
    private UserServiceImpl users;
    private StringRedisTemplate redis;
    private QueryChainWrapper<User> query;

    @BeforeEach @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        database = new StageOneDatabase();
        RbacRepository roles = database.repository();
        sa = new SaTestContext(roles);
        sa.beginRequest();
        users = spy(new UserServiceImpl());
        redis = mock(StringRedisTemplate.class);
        query = mock(QueryChainWrapper.class);
        doReturn(query).when(users).query();
        when(query.eq("phone", "13800000001")).thenReturn(query);
        when(query.one()).thenReturn(User.builder().id(1L).phone("13800000001").build());
        ReflectionTestUtils.setField(users, "stringRedisTemplate", redis);
        ReflectionTestUtils.setField(users, "rbacRepository", roles);
    }

    @AfterEach void tearDown() throws Exception {
        if (sa != null) sa.close();
        if (database != null) database.close();
    }

    private LoginFormDTO form() {
        LoginFormDTO form = new LoginFormDTO();
        form.setPhone("13800000001");
        form.setCode("123456");
        return form;
    }

    @Test @SuppressWarnings("unchecked")
    void successfulCodeCreatesSaTokenAndKeepsOriginalResponseShape() {
        doReturn(1L).when(redis).execute(any(RedisScript.class), anyList(), eq("123456"));
        Result result = users.login(form());
        assertTrue(result.getSuccess());
        assertTrue(result.getData() instanceof String);
        assertEquals("1", StpUtil.getLoginIdByToken((String) result.getData()));
        assertEquals(java.util.Collections.singletonList("USER"), database.repository().roles(1));
    }

    @Test @SuppressWarnings("unchecked")
    void rejectedCodeDoesNotQueryUserOrCreateSession() {
        doReturn(0L).when(redis).execute(any(RedisScript.class), anyList(), eq("123456"));
        assertFalse(users.login(form()).getSuccess());
        verify(users, never()).query();
        assertNull(StpUtil.getLoginIdDefaultNull());
    }
}
