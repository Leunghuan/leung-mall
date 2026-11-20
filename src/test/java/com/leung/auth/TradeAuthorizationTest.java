package com.leung.auth;
import com.leung.config.WebExceptionAdvice;
import com.leung.controller.*;
import com.leung.dto.*;
import com.leung.entity.VoucherOrder;
import com.leung.service.*;
import org.junit.jupiter.api.*;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 真实Sa-Token与RBAC，店铺检查复用实际AccessService；业务事务另有真实数据库用例。 */
class TradeAuthorizationTest {
    StageOneDatabase db;SaTestContext sa;MockMvc mvc;
    MerchantRedeemService redeem;RefundService refund;
    String user,merchant,admin;
    @BeforeEach void prepare() throws Exception {
        db=new StageOneDatabase();sa=new SaTestContext(db.repository());redeem=mock(MerchantRedeemService.class);refund=mock(RefundService.class);
        AccessService access=new AccessService(db.repository());
        when(redeem.redeem(anyLong())).thenAnswer(call->{long id=call.getArgument(0);access.requireShop(id,"voucher:redeem");return new VoucherOrder().setId(id).setStatus(3);});
        when(refund.request(anyLong(),anyLong(),any())).thenReturn(new RefundResultDTO());
        when(refund.resume(anyString(),anyLong())).thenReturn(new RefundResultDTO());
        mvc=MockMvcBuilders.standaloneSetup(new MerchantOrderController(redeem),new OrderRefundController(refund))
                .setControllerAdvice(new WebExceptionAdvice()).addInterceptors(new AuthorizationInterceptor(false)).addFilter(sa.filter()).build();
        user=sa.login(1);merchant=sa.login(2);admin=sa.login(3);sa.newRequest();
    }
    @AfterEach void clean() throws Exception{if(sa!=null)sa.close();if(db!=null)db.close();}
    @Test void anonymousAndOrdinaryUserCannotRedeemOrResumeRefund() throws Exception {
        mvc.perform(post("/merchant/orders/1/redeem")).andExpect(status().isUnauthorized());
        mvc.perform(post("/merchant/orders/1/redeem").header("authorization",user)).andExpect(status().isForbidden());
        mvc.perform(post("/admin/refunds/REF/retry").header("authorization",user)).andExpect(status().isForbidden());
        mvc.perform(post("/voucher-order/1/refund").contentType("application/json").content("{\"requestKey\":\"r\"}"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(refund);verifyNoInteractions(redeem);
    }
    @Test void merchantBindingIsCheckedEveryRequestAndAdminCanResume() throws Exception {
        mvc.perform(post("/merchant/orders/1/redeem").header("authorization",merchant)).andExpect(status().isOk()).andExpect(jsonPath("$.success").value(true));
        mvc.perform(post("/merchant/orders/2/redeem").header("authorization",merchant)).andExpect(status().isForbidden());
        db.jdbc.update("DELETE FROM tb_user_shop WHERE user_id=2");
        mvc.perform(post("/merchant/orders/1/redeem").header("authorization",merchant)).andExpect(status().isForbidden());
        mvc.perform(post("/admin/refunds/REF/retry").header("authorization",merchant)).andExpect(status().isForbidden());
        mvc.perform(post("/admin/refunds/REF/retry").header("authorization",admin)).andExpect(status().isOk());
        verify(refund).resume("REF",3L);
    }
    @Test void refundUserComesOnlyFromSession() throws Exception {
        mvc.perform(post("/voucher-order/1/refund").header("authorization",user).contentType("application/json")
                .content("{\"requestKey\":\"r\",\"userId\":2,\"amount\":1}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.success").value(true));
        verify(refund).request(eq(1L),eq(1L),argThat(r->r.getRequestKey().equals("r")));
    }
}
