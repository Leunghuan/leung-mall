package com.leung.auth;

import cn.dev33.satoken.SaManager;
import cn.dev33.satoken.stp.StpUtil;

import com.leung.config.WebExceptionAdvice;
import com.leung.controller.*;
import com.leung.dto.Result;
import com.leung.entity.Shop;
import com.leung.service.*;
import com.leung.utils.UserHolder;
import org.junit.jupiter.api.*;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

import javax.servlet.http.Cookie;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AuthorizationFlowTest {
    private StageOneDatabase database;
    private SaTestContext sa;
    private MockMvc mvc;
    private IShopService shops;
    private IVoucherService vouchers;
    private String userToken;
    private String merchantToken;
    private String adminToken;

    @BeforeEach
    void setUp() throws Exception {
        database = new StageOneDatabase();
        RbacRepository repository = database.repository();
        sa = new SaTestContext(repository);
        AccessService access = new AccessService(repository);
        shops = mock(IShopService.class);
        vouchers = mock(IVoucherService.class);
        when(shops.queryById(1L)).thenReturn(Result.ok("public shop"));
        when(shops.update(any(Shop.class))).thenReturn(Result.ok());
        when(shops.save(any())).thenAnswer(call -> { ((Shop) call.getArgument(0)).setId(99L); return true; });
        ShopController shopController = new ShopController();
        shopController.shopService = shops;
        ReflectionTestUtils.setField(shopController, "accessService", access);
        VoucherController voucherController = new VoucherController();
        ReflectionTestUtils.setField(voucherController, "voucherService", vouchers);
        ReflectionTestUtils.setField(voucherController, "accessService", access);
        UserController userController = new UserController();
        ReflectionTestUtils.setField(userController, "rbacRepository", repository);
        RbacAdminService target = new RbacAdminService(database.rbacMapper, database.userMapper, database.auditMapper, access, repository);
        TransactionInterceptor transaction = new TransactionInterceptor();
        transaction.setTransactionManager(new DataSourceTransactionManager(database.source));
        transaction.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        ProxyFactory proxy = new ProxyFactory(target);
        proxy.addAdvice(transaction);
        RbacAdminService rbac = (RbacAdminService) proxy.getProxy();
        mvc = MockMvcBuilders.standaloneSetup(shopController, voucherController, userController,
                        new AdminRbacController(rbac), new AdminMqController(),
                        new UploadController(mock(UploadedImageService.class)))
                .setControllerAdvice(new WebExceptionAdvice())
                .addInterceptors(new AuthorizationInterceptor(false)).addFilter(sa.filter()).build();
        userToken = sa.login(1);
        merchantToken = sa.login(2);
        adminToken = sa.login(3);
        sa.newRequest();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (sa != null) sa.close();
        if (database != null) database.close();
    }

    @Test void anonymousCanReadPublicShop() throws Exception {
        mvc.perform(get("/shop/1")).andExpect(status().isOk()).andExpect(jsonPath("$.success").value(true));
    }

    @Test void anonymousCannotCreateShop() throws Exception {
        mvc.perform(post("/shop").contentType("application/json").content("{\"name\":\"A\"}"))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.success").value(false));
        verify(shops, never()).save(any());
    }

    @Test void userCannotUpdateShop() throws Exception {
        mvc.perform(put("/shop").header("authorization", userToken).contentType("application/json").content("{\"id\":1}"))
                .andExpect(status().isForbidden());
        verify(shops, never()).update(any(Shop.class));
    }

    @Test void merchantCanUpdateOnlyBoundShop() throws Exception {
        mvc.perform(put("/shop").header("authorization", merchantToken).contentType("application/json").content("{\"id\":1}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.success").value(true));
        mvc.perform(put("/shop").header("authorization", merchantToken).contentType("application/json").content("{\"id\":2}"))
                .andExpect(status().isForbidden());
        verify(shops, times(1)).update(any(Shop.class));
    }

    @Test void merchantCannotCreateNewShop() throws Exception {
        mvc.perform(post("/shop").header("authorization", merchantToken).contentType("application/json").content("{}"))
                .andExpect(status().isForbidden());
    }

    @Test void adminCanCreateShop() throws Exception {
        mvc.perform(post("/shop").header("authorization", adminToken).contentType("application/json").content("{}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").value(99));
    }

    @Test void merchantVoucherCreationChecksShopOwnership() throws Exception {
        mvc.perform(post("/voucher/seckill").header("authorization", merchantToken).contentType("application/json")
                        .content("{\"shopId\":2}"))
                .andExpect(status().isForbidden());
        verify(vouchers, never()).addSeckillVoucher(any());
    }

    @Test void ordinaryUserCannotCreateVoucherOrGrantRole() throws Exception {
        mvc.perform(post("/voucher").header("authorization", userToken).contentType("application/json")
                .content("{\"shopId\":1}")).andExpect(status().isForbidden());
        mvc.perform(put("/admin/rbac/users/1/roles/ADMIN").header("authorization", userToken))
                .andExpect(status().isForbidden());
    }

    @Test void oldAdminSecretDoesNotBypassLogin() throws Exception {
        mvc.perform(post("/admin/mq/reconcile").header("X-Admin-Token", "changeme"))
                .andExpect(status().isUnauthorized());
    }

    @Test void administrationRequiresAdminPermission() throws Exception {
        mvc.perform(get("/admin/rbac/users/1").header("authorization", merchantToken)).andExpect(status().isForbidden());
        mvc.perform(get("/admin/rbac/users/1").header("authorization", adminToken)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.roles[0]").value("USER"));
    }

    @Test void bindingGrantsMerchantRoleAndUnbindingTakesEffectImmediately() throws Exception {
        mvc.perform(put("/admin/rbac/users/1/shops/2").header("authorization", adminToken))
                .andExpect(status().isOk()).andExpect(jsonPath("$.success").value(true));
        mvc.perform(put("/shop").header("authorization", userToken).contentType("application/json").content("{\"id\":2}"))
                .andExpect(status().isOk());
        mvc.perform(delete("/admin/rbac/users/1/shops/2").header("authorization", adminToken)).andExpect(status().isOk());
        mvc.perform(put("/shop").header("authorization", userToken).contentType("application/json").content("{\"id\":2}"))
                .andExpect(status().isForbidden());
    }

    @Test void roleRevocationAffectsExistingSessions() throws Exception {
        mvc.perform(delete("/admin/rbac/users/2/roles/MERCHANT").header("authorization", adminToken))
                .andExpect(status().isOk());
        mvc.perform(put("/shop").header("authorization", merchantToken).contentType("application/json").content("{\"id\":1}"))
                .andExpect(status().isForbidden());
    }

    @Test void logoutInvalidatesSession() throws Exception {
        mvc.perform(post("/user/logout").header("authorization", userToken)).andExpect(status().isOk());
        mvc.perform(get("/user/permissions").header("authorization", userToken)).andExpect(status().isUnauthorized());
    }

    @Test void kickoutInvalidatesTargetSessions() throws Exception {
        mvc.perform(post("/admin/rbac/users/1/kickout").header("authorization", adminToken)).andExpect(status().isOk());
        mvc.perform(get("/user/permissions").header("authorization", userToken)).andExpect(status().isUnauthorized());
    }

    @Test void cookieAndQueryParameterCannotSupplyToken() throws Exception {
        mvc.perform(get("/user/permissions").cookie(new Cookie("authorization", userToken)))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/user/permissions").param("authorization", userToken)).andExpect(status().isUnauthorized());
    }

    @Test void oldTokenNamespaceIsNotAcceptedAndThreadLocalIsCleared() throws Exception {
        mvc.perform(get("/user/permissions").header("authorization", "old-login-hash-token"))
                .andExpect(status().isUnauthorized());
        assertNull(UserHolder.getUser());
        mvc.perform(put("/shop").header("authorization", userToken).contentType("application/json").content("{\"id\":1}"))
                .andExpect(status().isForbidden());
        assertNull(UserHolder.getUser());
    }

    @Test void adminCannotRemoveOwnAdminRole() throws Exception {
        mvc.perform(delete("/admin/rbac/users/3/roles/ADMIN").header("authorization", adminToken))
                .andExpect(jsonPath("$.success").value(false));
        assertTrue(database.repository().roles(3).contains("ADMIN"));
    }

    @Test void auditFailureRollsBackRoleChange() throws Exception {
        database.jdbc.execute("DROP TABLE tb_auth_audit");
        mvc.perform(put("/admin/rbac/users/1/roles/ADMIN").header("authorization", adminToken))
                .andExpect(jsonPath("$.success").value(false));
        assertFalse(database.repository().roles(1).contains("ADMIN"));
    }

    @Test void publicReadRenewsValidSessionActivity() throws Exception {
        String key = StpUtil.getStpLogic().splicingKeyLastActiveTime(userToken);
        long earlier = System.currentTimeMillis() - 300_000;
        SaManager.getSaTokenDao().update(key, String.valueOf(earlier));
        mvc.perform(get("/shop/1").header("authorization", userToken)).andExpect(status().isOk());
        assertTrue(StpUtil.getStpLogic().getTokenLastActiveTime(userToken) > earlier);
    }

    @Test void inactiveTokenCannotBeRevivedByPublicRead() throws Exception {
        String key = StpUtil.getStpLogic().splicingKeyLastActiveTime(userToken);
        SaManager.getSaTokenDao().update(key, String.valueOf(System.currentTimeMillis() - 1_801_000));
        mvc.perform(get("/shop/1").header("authorization", userToken)).andExpect(status().isOk());
        mvc.perform(get("/user/permissions").header("authorization", userToken)).andExpect(status().isUnauthorized());
    }

    @Test void anonymousCannotUploadOrDeleteImages() throws Exception {
        mvc.perform(delete("/upload/blog").param("name", "/blogs/a/b/00000000-0000-0000-0000-000000000000.png"))
                .andExpect(status().isUnauthorized());
        mvc.perform(multipart("/upload/blog").file("file", new byte[]{1})).andExpect(status().isUnauthorized());
    }

    @Test void migrationCanBeRepeatedWithoutGrantingPrivilege() throws Exception {
        database.migrate();
        assertEquals(java.util.Collections.singletonList("USER"), database.repository().roles(1));
    }
}
