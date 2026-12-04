/** 业务 HTTP 边界：真实 MVC/Jackson/权限切面验证服务端付款人、取消角色及必填工单幂等头。 */
package com.fancy.taxiagent.business;

import com.fancy.taxiagent.aspect.PermissionAspect;
import com.fancy.taxiagent.controller.*;
import com.fancy.taxiagent.domain.dto.TicketCreateReqDTO;
import com.fancy.taxiagent.domain.enums.UserRole;
import com.fancy.taxiagent.exception.GlobalExceptionHandler;
import com.fancy.taxiagent.security.UserTokenContext;
import com.fancy.taxiagent.service.*;
import org.junit.jupiter.api.*;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class BusinessHttpTest {
    final RideOrderService orders = mock(RideOrderService.class);
    final TicketService tickets = mock(TicketService.class);
    final MockMvc mvc = MockMvcBuilders.standaloneSetup(
            protectedController(new RideOrderController(orders, mock(DriverLocationService.class))), protectedController(new TicketController(tickets)))
            .setControllerAdvice(new GlobalExceptionHandler()).build();

    private static Object protectedController(Object controller) {
        AspectJProxyFactory proxy = new AspectJProxyFactory(controller); proxy.setProxyTargetClass(true); proxy.addAspect(new PermissionAspect()); return proxy.getProxy();
    }
    @BeforeEach void identity() { BusinessFixture.user(1, "USER"); }
    @AfterEach void clear() { UserTokenContext.clear(); }

    /** 请求体的旧系统角色字段不能影响传给业务服务的认证角色。 */
    @Test void cancellationAndPaymentUseAuthenticatedIdentity() throws Exception {
        when(orders.cancelOrder(anyString(), anyString(), any(), any())).thenReturn("0");
        mvc.perform(post("/order/1001/cancel").contentType(MediaType.APPLICATION_JSON).content("{\"cancelRole\":3,\"cancelReason\":\"取消\"}"))
                .andExpect(jsonPath("$.code").value(200));
        verify(orders).cancelOrder("1001", "1", UserRole.USER, "取消");
        mvc.perform(post("/order/1001/pay").contentType(MediaType.APPLICATION_JSON).content("{\"payerId\":\"2\",\"payChannel\":1,\"tradeNo\":\"trade\"}"))
                .andExpect(jsonPath("$.code").value(200));
        verify(orders).payOrder("1001", "1", 1, "trade");
    }
    /** 头与令牌覆盖请求体伪造身份；服务层再验证实际业务参数。 */
    @Test void ticketHeaderAndUserOverrideBodyIdentity() throws Exception {
        when(tickets.submitTicket(any())).thenAnswer(call -> {
            TicketCreateReqDTO input = call.getArgument(0);
            assertThat(input.getUserId()).isEqualTo("1"); assertThat(input.getCreationKey()).isEqualTo("api_one"); return "T1";
        });
        mvc.perform(post("/ticket/submit").header("Idempotency-Key", "one").contentType(MediaType.APPLICATION_JSON)
                .content("{\"userId\":\"2\",\"creationKey\":\"spoofed\",\"title\":\"费用问题\",\"content\":\"请核对\",\"ticketType\":1}"))
                .andExpect(jsonPath("$.code").value(200)).andExpect(jsonPath("$.data").value("T1"));
    }
    /** 缺头、非法头和未登录都在业务入口之前结束。 */
    @Test void missingInvalidHeaderAndUnauthenticatedRequestsAreRejected() throws Exception {
        mvc.perform(post("/ticket/submit").contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(jsonPath("$.code").value(400));
        mvc.perform(post("/ticket/submit").header("Idempotency-Key", "bad key").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(jsonPath("$.code").value(400));
        UserTokenContext.clear();
        mvc.perform(post("/ticket/submit").header("Idempotency-Key", "one").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(jsonPath("$.code").value(401));
        verifyNoInteractions(tickets);
    }
}
