/** 下单 HTTP 协议测试：真实 MVC/Jackson/异常处理核对必填幂等头与服务器身份，登录拦截器由既有鉴权负责。 */
package com.fancy.taxiagent.tasks;

import com.fancy.taxiagent.controller.RideOrderController;
import com.fancy.taxiagent.domain.dto.CreateOrderDTO;
import com.fancy.taxiagent.exception.GlobalExceptionHandler;
import com.fancy.taxiagent.security.*;
import com.fancy.taxiagent.service.*;
import org.junit.jupiter.api.*;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class OrderCreationHttpTest {
    private final RideOrderService service = mock(RideOrderService.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new RideOrderController(service, mock(DriverLocationService.class)))
            .setControllerAdvice(new GlobalExceptionHandler()).build();

    @BeforeEach void identity() { UserTokenContext.set(UserToken.builder().userId(1L).role("USER").build()); }
    @AfterEach void clearIdentity() { UserTokenContext.clear(); }

    /** 请求头是唯一外部幂等输入，用户、计价和轨迹引用全部由服务器确定。 */
    @Test
    void headerAndAuthenticatedUserOverrideClientIdentityAndPrice() throws Exception {
        when(service.createOrder(any())).thenAnswer(invocation -> {
            CreateOrderDTO dto = invocation.getArgument(0);
            assertThat(dto.getUserId()).isEqualTo("1"); assertThat(dto.getCreationKey()).isEqualTo("api_opaque");
            assertThat(dto.getEstPrice()).isNull(); assertThat(dto.getEstDistance()).isNull();
            assertThat(dto.getRadio()).isNull(); assertThat(dto.getMongoTraceId()).isNull();
            return "1001";
        });
        mvc.perform(post("/order").header("Idempotency-Key", "opaque").contentType(MediaType.APPLICATION_JSON)
                .content("{\"userId\":\"2\",\"creationKey\":\"task_spoofed\",\"estPrice\":1,\"estDistance\":1,\"radio\":1,\"mongoTraceId\":\"client\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(200)).andExpect(jsonPath("$.data").value("1001"));
        verify(service).createOrder(any());
    }

    /** 缺少请求头在 MVC 层拒绝，返回现有 Result 参数错误码而非内部错误。 */
    @Test
    void missingIdempotencyHeaderNeverReachesBusinessService() throws Exception {
        mvc.perform(post("/order").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(400));
        verifyNoInteractions(service);
    }

    /** 不合法的头、空请求体和非数字坐标均在输入边界结束，不进行下单准备。 */
    @Test
    void invalidHeaderAndJsonNeverReachBusinessService() throws Exception {
        for (String key : new String[]{"bad key", "a".repeat(65)})
            mvc.perform(post("/order").header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content("{}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(400));
        for (String body : new String[]{"null", "[]", "{\"startLat\":{}}"})
            mvc.perform(post("/order").header("Idempotency-Key", "opaque").contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(400));
        verifyNoInteractions(service);
    }
}
