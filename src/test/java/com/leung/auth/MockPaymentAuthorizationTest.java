package com.leung.auth;

import com.leung.config.WebExceptionAdvice;
import com.leung.controller.MockPaymentController;
import com.leung.dto.MockPaymentRequest;
import com.leung.dto.PaymentResultDTO;
import com.leung.service.MockPaymentService;
import org.junit.jupiter.api.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 使用真实Sa-Token拦截器，验证接口不是匿名入口，且用户身份只取会话。 */
class MockPaymentAuthorizationTest {
    private StageOneDatabase db;
    private SaTestContext sa;
    private MockPaymentService service;
    private MockMvc mvc;
    @BeforeEach void prepare() throws Exception {
        db=new StageOneDatabase(); sa=new SaTestContext(db.repository()); service=mock(MockPaymentService.class);
        mvc=MockMvcBuilders.standaloneSetup(new MockPaymentController(service)).setControllerAdvice(new WebExceptionAdvice())
                .addInterceptors(new AuthorizationInterceptor(false)).addFilter(sa.filter()).build();
    }
    @AfterEach void clean() throws Exception { if(sa!=null) sa.close(); if(db!=null) db.close(); }
    @Test void anonymousCannotTriggerMockPayment() throws Exception {
        mvc.perform(post("/payments/mock").contentType("application/json").content("{\"orderId\":101,\"requestKey\":\"k\"}"))
                .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.success").value(false));
        verifyNoInteractions(service);
    }
    @Test void authenticatedIdentityComesFromTokenAndClientCannotSupplyAmountOrUser() throws Exception {
        String token=sa.login(1); sa.newRequest();
        when(service.pay(eq(1L),any())).thenReturn(new PaymentResultDTO());
        mvc.perform(post("/payments/mock").header("authorization",token).contentType("application/json")
                .content("{\"orderId\":101,\"requestKey\":\"k\",\"userId\":999,\"amount\":1}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.success").value(true));
        verify(service).pay(eq(1L),argThat((MockPaymentRequest r)->r.getOrderId()==101L && r.getRequestKey().equals("k")));
    }
}
