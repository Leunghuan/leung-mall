package com.leung.auth;

import cn.dev33.satoken.SaManager;
import cn.dev33.satoken.config.SaTokenConfig;
import cn.dev33.satoken.context.SaTokenContext;
import cn.dev33.satoken.context.SaTokenContextForThreadLocal;
import cn.dev33.satoken.context.mock.*;
import cn.dev33.satoken.dao.SaTokenDao;
import cn.dev33.satoken.dao.SaTokenDaoDefaultImpl;
import cn.dev33.satoken.servlet.model.*;
import cn.dev33.satoken.stp.StpInterface;
import cn.dev33.satoken.stp.StpUtil;
import com.leung.utils.UserHolder;

import javax.servlet.Filter;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/** 使用隔离的内存存储，测试真实的 Sa-Token 会话和权限逻辑。 */
final class SaTestContext implements AutoCloseable {
    private final SaTokenConfig oldConfig = SaManager.getConfig();
    private final SaTokenDao oldDao = SaManager.getSaTokenDao();
    private final SaTokenContext oldContext = SaManager.getSaTokenContext();
    private final StpInterface oldProvider = SaManager.getStpInterface();
    private final SaTokenDaoDefaultImpl dao = new SaTokenDaoDefaultImpl();
    private final SaTokenContextForThreadLocal context = new SaTokenContextForThreadLocal();

    SaTestContext(RbacRepository repository) {
        SaManager.setConfig(new SaTokenConfig().setTokenName("authorization").setIsReadCookie(false)
                .setIsReadBody(false).setIsWriteHeader(false).setIsPrint(false).setActiveTimeout(1800));
        dao.init();
        SaManager.setSaTokenDao(dao);
        SaManager.setSaTokenContext(context);
        SaManager.setStpInterface(new SaPermissionProvider(repository));
    }

    String login(long userId) {
        beginRequest();
        StpUtil.login(userId);
        return StpUtil.getTokenValue();
    }

    void beginRequest() {
        context.setContext(new SaRequestForMock(), new SaResponseForMock(), new SaStorageForMock());
    }

    void newRequest() {
        context.clearContext();
    }

    Filter filter() {
        return (request, response, chain) -> {
            context.setContext(new SaRequestForServlet((HttpServletRequest) request),
                    new SaResponseForServlet((HttpServletResponse) response), new SaStorageForServlet((HttpServletRequest) request));
            try {
                chain.doFilter(request, response);
            } finally {
                context.clearContext();
            }
        };
    }

    @Override
    public void close() {
        context.clearContext();
        UserHolder.removeUser();
        dao.destroy();
        SaManager.setConfig(oldConfig);
        SaManager.setSaTokenDao(oldDao);
        SaManager.setSaTokenContext(oldContext);
        SaManager.setStpInterface(oldProvider);
    }
}
